package com.aptos.inventory.support;

import com.aptos.inventory.checkout.PaymentGateway;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;

/**
 * In-memory payment provider with the same semantics as harness/payment_mock.py:
 * dedup by ref, void leaves a tombstone, and the token decides the outcome.
 * Tokens: ok, decline, timeout-charged, timeout-not-charged, random (deterministic per ref).
 */
public final class FakePayments implements PaymentGateway {

    private final Map<String, String> ledger = new HashMap<>();
    private final Map<String, Long> amounts = new HashMap<>();
    private volatile boolean down;

    public void setDown(boolean down) {
        this.down = down;
    }

    @Override
    public synchronized Result charge(String ref, long amountMinor, String token) {
        if (down) {
            return Result.UNKNOWN;
        }
        String existing = ledger.get(ref);
        if (existing != null) {
            return existing.equals("CHARGED") ? Result.CHARGED : Result.DECLINED;
        }
        String outcome = token.equals("random") ? randomOutcome(ref) : token;
        switch (outcome) {
            case "ok" -> {
                record(ref, "CHARGED", amountMinor);
                return Result.CHARGED;
            }
            case "decline" -> {
                record(ref, "DECLINED", amountMinor);
                return Result.DECLINED;
            }
            case "timeout-charged" -> {
                record(ref, "CHARGED", amountMinor);
                return Result.UNKNOWN;
            }
            case "timeout-not-charged" -> {
                return Result.UNKNOWN;
            }
            default -> throw new IllegalArgumentException("unknown test token " + token);
        }
    }

    @Override
    public synchronized Result lookup(String ref) {
        if (down) {
            return Result.UNKNOWN;
        }
        String s = ledger.get(ref);
        return s == null ? Result.NOT_FOUND : Result.valueOf(s);
    }

    @Override
    public synchronized Result voidCharge(String ref) {
        if (down) {
            return Result.UNKNOWN;
        }
        String s = ledger.putIfAbsent(ref, "VOIDED");
        return s == null ? Result.VOIDED : Result.valueOf(s);
    }

    /** A charge that arrives late (after a timeout). Rejected if the ref was voided meanwhile. */
    public synchronized boolean lateCharge(String ref, long amountMinor) {
        if (ledger.containsKey(ref)) {
            return false;
        }
        record(ref, "CHARGED", amountMinor);
        return true;
    }

    public synchronized String status(String ref) {
        return ledger.get(ref);
    }

    /** ref -> amount for every successful charge. */
    public synchronized Map<String, Long> charged() {
        Map<String, Long> out = new HashMap<>();
        ledger.forEach((ref, s) -> {
            if (s.equals("CHARGED")) {
                out.put(ref, amounts.get(ref));
            }
        });
        return out;
    }

    private void record(String ref, String status, long amountMinor) {
        ledger.put(ref, status);
        amounts.put(ref, amountMinor);
    }

    private static String randomOutcome(String ref) {
        double r = new Random(ref.hashCode()).nextDouble();
        if (r < 0.15) {
            return "decline";
        }
        if (r < 0.175) {
            return "timeout-charged";
        }
        if (r < 0.20) {
            return "timeout-not-charged";
        }
        return "ok";
    }
}
