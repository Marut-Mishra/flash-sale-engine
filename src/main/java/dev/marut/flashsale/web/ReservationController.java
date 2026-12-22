package dev.marut.flashsale.web;

import dev.marut.flashsale.reservation.HoldResult;
import dev.marut.flashsale.reservation.ReservationProperties;
import dev.marut.flashsale.reservation.ReservationService;
import dev.marut.flashsale.strategy.StrategyType;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/reservations")
public class ReservationController {

    private final ReservationService service;
    private final ReservationProperties props;

    public ReservationController(ReservationService service, ReservationProperties props) {
        this.service = service;
        this.props = props;
    }

    /**
     * 201 held · 200 idempotent replay · 409 SOLD_OUT / ALREADY_RESERVED · 503 CONTENTION (retry).
     * `strategy` and `gate` override the configuration, so a load test can compare them on one deployment.
     */
    @PostMapping
    public ResponseEntity<?> hold(@Valid @RequestBody Dtos.CreateHold req,
                                  @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
                                  @RequestParam(required = false) StrategyType strategy,
                                  @RequestParam(required = false) Boolean gate) {
        StrategyType type = strategy != null ? strategy : props.strategy();
        boolean useGate = gate != null ? gate : props.redisGate();
        HoldResult r = service.hold(req.sku(), req.userId(), req.quantity(), idempotencyKey, type, useGate);
        return switch (r.outcome()) {
            case HELD -> {
                var body = Dtos.ReservationView.of(r.reservation());
                yield r.replayed()
                        ? ResponseEntity.ok(body)
                        : ResponseEntity.created(URI.create("/api/v1/reservations/" + body.id())).body(body);
            }
            case SOLD_OUT -> problem(HttpStatus.CONFLICT, "SOLD_OUT", "Not enough stock left for " + req.sku());
            case ALREADY_RESERVED -> problem(HttpStatus.CONFLICT, "ALREADY_RESERVED",
                    "User " + req.userId() + " already holds " + req.sku());
            case CONTENTION -> ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header("Retry-After", "1")
                    .body(problemBody(HttpStatus.SERVICE_UNAVAILABLE, "CONTENTION", "Too much contention, retry"));
        };
    }

    @GetMapping("/{id}")
    public Dtos.ReservationView get(@PathVariable UUID id) {
        return Dtos.ReservationView.of(service.get(id));
    }

    @PostMapping("/{id}/confirm")
    public Dtos.ReservationView confirm(@PathVariable UUID id) {
        return Dtos.ReservationView.of(service.confirm(id));
    }

    @PostMapping("/{id}/cancel")
    public Dtos.ReservationView cancel(@PathVariable UUID id) {
        return Dtos.ReservationView.of(service.cancel(id));
    }

    private static ResponseEntity<ProblemDetail> problem(HttpStatus status, String code, String detail) {
        return ResponseEntity.status(status).body(problemBody(status, code, detail));
    }

    private static ProblemDetail problemBody(HttpStatus status, String code, String detail) {
        ProblemDetail p = ProblemDetail.forStatusAndDetail(status, detail);
        p.setTitle(code);
        return p;
    }
}
