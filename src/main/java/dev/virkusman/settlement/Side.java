package dev.virkusman.settlement;

public enum Side {
    DEBIT("D"), CREDIT("C");

    private final String code;

    Side(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }

    public Side opposite() {
        return this == DEBIT ? CREDIT : DEBIT;
    }

    public static Side fromCode(String code) {
        return "D".equals(code.trim()) ? DEBIT : CREDIT;
    }
}
