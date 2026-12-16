package com.guangxu.studio.release.core;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.math.RoundingMode;

/** Amounts are represented in account balance units with at most two decimal places. */
public final class ReleaseAmount {
    public static final BigDecimal MIN_PAID = new BigDecimal("0.01");
    public static final BigDecimal MAX_BALANCE = BigDecimal.valueOf(Long.MAX_VALUE);

    private ReleaseAmount() {}

    public static BigDecimal input(JsonNode node, BigDecimal minimum, BigDecimal maximum, String message) {
        if (node == null || !node.isNumber()) throw ReleaseInput.invalid(message);
        BigDecimal value = node.decimalValue();
        if (value.scale() > 2 || value.compareTo(minimum) < 0 || value.compareTo(maximum) > 0) {
            throw ReleaseInput.invalid(message);
        }
        return value.setScale(2, RoundingMode.UNNECESSARY);
    }

    public static BigDecimal exact(Object value) {
        if (!(value instanceof Number number)) throw new IllegalArgumentException("Expected a numeric amount");
        BigDecimal decimal = number instanceof BigDecimal amount ? amount : new BigDecimal(number.toString());
        return decimal.setScale(2, RoundingMode.UNNECESSARY);
    }

    public static String text(BigDecimal amount) {
        return amount.stripTrailingZeros().toPlainString();
    }

    public static String display(BigDecimal amount) {
        return amount.setScale(2, RoundingMode.UNNECESSARY).toPlainString();
    }
}
