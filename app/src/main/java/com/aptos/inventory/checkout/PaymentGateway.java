package com.aptos.inventory.checkout;

/**
 * The payment provider. The order id is the payment reference, and the provider deduplicates
 * charges by reference, so calling charge() twice for one order can never charge twice.
 */
public interface PaymentGateway {

    enum Result { CHARGED, DECLINED, VOIDED, NOT_FOUND, UNKNOWN }

    /** CHARGED, DECLINED, or UNKNOWN (timeout, connection error, 5xx). */
    Result charge(String ref, long amountMinor, String token);

    /** What the provider knows about ref: CHARGED, DECLINED, VOIDED, NOT_FOUND, or UNKNOWN if unreachable. */
    Result lookup(String ref);

    /**
     * Makes sure ref will never be charged: VOIDED if it was not charged (a later charge for ref is
     * rejected), CHARGED if it already was, DECLINED if it was declined, UNKNOWN if unreachable.
     */
    Result voidCharge(String ref);
}
