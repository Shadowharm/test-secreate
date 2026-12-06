package secreate.app.session;

import java.util.Arrays;

enum DemoAccount {
    FIRST_INITIATOR("initiator-1", "Инициатор 1", Role.INITIATOR),
    SECOND_INITIATOR("initiator-2", "Инициатор 2", Role.INITIATOR),
    OPERATOR("operator", "Оператор", Role.OPERATOR);

    final String userId;
    final String displayName;
    final Role role;

    DemoAccount(String userId, String displayName, Role role) {
        this.userId = userId;
        this.displayName = displayName;
        this.role = role;
    }

    static DemoAccount byId(String userId) {
        return Arrays.stream(values())
                .filter(account -> account.userId.equals(userId))
                .findFirst()
                .orElseThrow();
    }

    public enum Role {
        INITIATOR,
        OPERATOR
    }
}
