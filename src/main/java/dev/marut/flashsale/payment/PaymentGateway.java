package dev.marut.flashsale.payment;

/**
 * A card/UPI payment provider. Both calls are idempotent on `paymentRef`: calling charge twice with the
 * same ref never charges twice, it returns the first outcome. That is what makes retries and recovery safe.
 */
public interface PaymentGateway {

    enum Status {
        SUCCEEDED,
        DECLINED,
        UNKNOWN   // timeout / lost response: the charge may or may not have happened
    }

    Status charge(String paymentRef, long amountPaise);

    void refund(String paymentRef);
}
