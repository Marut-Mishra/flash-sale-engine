package dev.marut.flashsale.reservation;

public record HoldResult(Outcome outcome, Reservation reservation, boolean replayed) {

    public enum Outcome {
        HELD,              // stock taken, reservation created (or replayed via idempotency key)
        SOLD_OUT,          // not enough stock left
        ALREADY_RESERVED,  // this user already has a live reservation for this SKU
        CONTENTION         // optimistic strategy ran out of retries; safe for the client to retry
    }

    static HoldResult held(Reservation r)     { return new HoldResult(Outcome.HELD, r, false); }
    static HoldResult replayed(Reservation r) { return new HoldResult(Outcome.HELD, r, true); }
    static HoldResult soldOut()               { return new HoldResult(Outcome.SOLD_OUT, null, false); }
    static HoldResult alreadyReserved()       { return new HoldResult(Outcome.ALREADY_RESERVED, null, false); }
    static HoldResult contention()            { return new HoldResult(Outcome.CONTENTION, null, false); }
}
