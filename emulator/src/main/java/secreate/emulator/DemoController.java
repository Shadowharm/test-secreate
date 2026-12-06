package secreate.emulator;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

import static org.springframework.http.HttpStatus.NO_CONTENT;

@RestController
@ConditionalOnProperty(name = "secreate.emulator.demo-enabled", havingValue = "true")
class DemoController {
    private final DemoModes modes;
    private final Operations operations;

    DemoController(DemoModes modes, Operations operations) {
        this.modes = modes;
        this.operations = operations;
    }

    @GetMapping("/demo")
    ResponseEntity<Resource> page() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.TEXT_HTML)
                .body(new ClassPathResource("demo/index.html"));
    }

    @GetMapping("/demo/panel.js")
    ResponseEntity<Resource> script() {
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("text/javascript"))
                .body(new ClassPathResource("demo/panel.js"));
    }

    @GetMapping("/demo/api/modes")
    DemoModes.Modes modes() {
        return modes.current();
    }

    @PutMapping(path = "/demo/api/modes", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(NO_CONTENT)
    void setModes(@RequestHeader(value = "X-Emulator-Demo", required = false) String header,
                  @RequestBody DemoModes.Modes requested) {
        requireDemoHeader(header);
        modes.update(requested);
    }

    @GetMapping("/demo/api/operations")
    List<OperationState> recent() {
        return operations.recent();
    }

    @GetMapping("/demo/api/operations/{operationId}")
    Operations.Details details(@PathVariable String operationId) {
        return operations.details(IntegrationController.parseId(operationId));
    }

    @PostMapping("/demo/api/operations/{operationId}/replay")
    @ResponseStatus(NO_CONTENT)
    void replay(@PathVariable String operationId,
                @RequestHeader(value = "X-Emulator-Demo", required = false) String header) {
        requireDemoHeader(header);
        operations.replay(IntegrationController.parseId(operationId));
    }

    private static void requireDemoHeader(String header) {
        if (!"1".equals(header)) {
            throw new EmulatorError(403, "DEMO_HEADER_REQUIRED", "Запрос должен исходить из панели эмулятора.", null);
        }
    }
}
