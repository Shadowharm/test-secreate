package secreate.emulator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.DeferredResult;
import secreate.emulator.OperationState.Inputs;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api/integration/v1/operations")
class IntegrationController {
    private static final Logger LOG = LoggerFactory.getLogger(IntegrationController.class);
    private static final Pattern UUID_FORMAT = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final Pattern WAREHOUSE = Pattern.compile("WH-[0-9]{2}");
    private static final Pattern BATCH = Pattern.compile("[A-Za-z0-9-]{3,20}");

    private final Operations operations;
    private final DemoModes demo;
    private final EmulatorSettings settings;
    private final JsonMapper json;

    IntegrationController(Operations operations, DemoModes demo, EmulatorSettings settings, JsonMapper json) {
        this.operations = operations;
        this.demo = demo;
        this.settings = settings;
        this.json = json;
    }

    @PutMapping("/{operationId}")
    DeferredResult<ResponseEntity<OperationState>> put(
            @PathVariable String operationId,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestHeader(value = "X-Attempt-Id", required = false) String attemptId,
            @RequestBody(required = false) String body) {
        authenticate(authorization);
        var modes = demo.current();
        if (modes.unavailable()) {
            throw EmulatorError.unavailable();
        }
        UUID id = parseId(operationId);
        var receipt = operations.accept(id, parseId(attemptId), parseInputs(body), modes);
        if (receipt.conflict()) {
            throw new EmulatorError(409, "OPERATION_PAYLOAD_CONFLICT",
                    "Этот ID операции уже связан с другими вводными.", id);
        }

        var response = new DeferredResult<ResponseEntity<OperationState>>(settings.lostResponseTimeout().toMillis(),
                ResponseEntity.status(504).build());
        if (!receipt.loseResponse()) {
            response.setResult(ResponseEntity.ok(receipt.snapshot()));
        }
        return response;
    }

    @GetMapping("/{operationId}")
    OperationState get(@PathVariable String operationId,
                       @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        authenticate(authorization);
        return operations.find(parseId(operationId));
    }

    static UUID parseId(String value) {
        if (value == null || !UUID_FORMAT.matcher(value).matches()) {
            throw EmulatorError.invalidMessage();
        }
        return UUID.fromString(value);
    }

    private void authenticate(String authorization) {
        if (settings.inboundToken().isBlank() || authorization == null
                || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)
                || !MessageDigest.isEqual(settings.inboundToken().getBytes(StandardCharsets.UTF_8),
                authorization.substring(7).getBytes(StandardCharsets.UTF_8))) {
            LOG.warn("Rejected emulator integration request with an invalid service token");
            throw new EmulatorError(401, "INVALID_SERVICE_TOKEN", "Неверный токен сервиса.", null);
        }
    }

    private Inputs parseInputs(String body) {
        if (body == null) {
            throw EmulatorError.invalidMessage();
        }

        JsonNode request;
        try {
            request = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(body);
        } catch (JacksonException exception) {
            throw EmulatorError.invalidMessage();
        }

        if (request == null || !request.isObject() || !request.path("inputs").isObject()
                || !request.path("contractVersion").isIntegralNumber() || !request.path("contractVersion").canConvertToInt()
                || request.path("contractVersion").intValue() != 1) {
            throw EmulatorError.invalidMessage();
        }

        JsonNode inputs = request.path("inputs");
        return new Inputs(parseCode(inputs.path("warehouseCode"), WAREHOUSE),
                parseCode(inputs.path("batchCode"), BATCH).toUpperCase(Locale.ROOT),
                parseQuantity(inputs.path("expectedQuantity"), 1), parseQuantity(inputs.path("actualQuantity"), 0));
    }

    private static String parseCode(JsonNode node, Pattern pattern) {
        if (!node.isString()) {
            throw EmulatorError.invalidMessage();
        }
        String value = node.asString().strip();
        if (!pattern.matcher(value).matches()) {
            throw EmulatorError.invalidMessage();
        }
        return value;
    }

    private static int parseQuantity(JsonNode node, int minimum) {
        if (!node.isIntegralNumber() || !node.canConvertToInt()
                || node.intValue() < minimum || node.intValue() > 1_000_000) {
            throw EmulatorError.invalidMessage();
        }
        return node.intValue();
    }
}
