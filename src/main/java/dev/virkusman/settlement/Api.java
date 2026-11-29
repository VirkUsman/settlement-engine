package dev.virkusman.settlement;

import dev.virkusman.settlement.LedgerException.Kind;
import dev.virkusman.settlement.Netting.Obligation;
import dev.virkusman.settlement.Views.AccountView;
import dev.virkusman.settlement.Views.BatchView;
import dev.virkusman.settlement.Views.EntryView;
import dev.virkusman.settlement.Views.Line;
import dev.virkusman.settlement.Views.PostResult;
import dev.virkusman.settlement.Views.TrialBalance;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

@RestController
@RequestMapping("/api")
@Validated
public class Api {

    public record CreateAccount(@NotBlank @Size(max = 64) String code, @NotBlank @Size(max = 200) String name,
                                @NotBlank @Pattern(regexp = "[A-Z]{3}") String currency, @NotNull Side normalSide,
                                boolean allowNegative) {
    }

    public record Transfer(@NotNull UUID from, @NotNull UUID to, @Positive long amount, @Size(max = 500) String description) {
    }

    public record EntryLine(@NotNull UUID accountId, @NotNull Side side, @Positive long amount) {
    }

    public record CreateEntry(@Size(max = 500) String description, @NotEmpty @Size(max = 1000) List<@Valid EntryLine> lines) {
    }

    public record Reverse(@Size(max = 500) String description) {
    }

    public record ObligationRequest(@NotNull UUID payer, @NotNull UUID payee, @Positive long amount) {
    }

    public record CreateBatch(@NotBlank @Pattern(regexp = "[A-Z]{3}") String currency,
                              @NotEmpty @Size(max = 10000) List<@Valid ObligationRequest> obligations) {
    }

    private static final String KEY_RULE = "Idempotency-Key";

    private final LedgerService ledger;
    private final BatchService batches;

    public Api(LedgerService ledger, BatchService batches) {
        this.ledger = ledger;
        this.batches = batches;
    }

    @PostMapping("/accounts")
    public ResponseEntity<AccountView> createAccount(@Valid @RequestBody CreateAccount r) {
        AccountView v = ledger.createAccount(r.code(), r.name(), r.currency(), r.normalSide(), r.allowNegative());
        return ResponseEntity.created(URI.create("/api/accounts/" + v.id())).body(v);
    }

    @GetMapping("/accounts/{id}")
    public AccountView account(@PathVariable UUID id) {
        return ledger.getAccount(id);
    }

    @PostMapping("/transfers")
    public ResponseEntity<EntryView> transfer(@RequestHeader(KEY_RULE) @NotBlank @Size(max = 128) String key,
                                              @Valid @RequestBody Transfer r) {
        return respond(ledger.transfer(key, r.from(), r.to(), r.amount(), r.description()));
    }

    @PostMapping("/entries")
    public ResponseEntity<EntryView> entry(@RequestHeader(KEY_RULE) @NotBlank @Size(max = 128) String key,
                                           @Valid @RequestBody CreateEntry r) {
        List<Line> lines = r.lines().stream().map(l -> new Line(l.accountId(), l.side(), l.amount())).toList();
        return respond(ledger.post(new LedgerService.PostCommand(key, r.description(), null, lines)));
    }

    @PostMapping("/entries/{id}/reverse")
    public ResponseEntity<EntryView> reverse(@PathVariable UUID id,
                                             @RequestHeader(KEY_RULE) @NotBlank @Size(max = 128) String key,
                                             @Valid @RequestBody(required = false) Reverse r) {
        return respond(ledger.reverse(id, key, r == null ? null : r.description()));
    }

    @GetMapping("/entries/{id}")
    public EntryView entry(@PathVariable UUID id) {
        return ledger.findEntry(id).orElseThrow(() -> new LedgerException(Kind.ENTRY_NOT_FOUND, "no entry " + id));
    }

    @PostMapping("/batches")
    public ResponseEntity<BatchView> createBatch(@Valid @RequestBody CreateBatch r) {
        List<Obligation> obligations = r.obligations().stream()
                .map(o -> new Obligation(o.payer(), o.payee(), o.amount())).toList();
        BatchView v = batches.create(r.currency(), obligations);
        return ResponseEntity.created(URI.create("/api/batches/" + v.id())).body(v);
    }

    @PostMapping("/batches/{id}/settle")
    public BatchView settle(@PathVariable UUID id) {
        return batches.settle(id);
    }

    @GetMapping("/batches/{id}")
    public BatchView batch(@PathVariable UUID id) {
        return batches.get(id);
    }

    @GetMapping("/ledger/trial-balance")
    public TrialBalance trialBalance() {
        return ledger.trialBalance();
    }

    private static ResponseEntity<EntryView> respond(PostResult r) {
        ResponseEntity.BodyBuilder b = r.replayed() ? ResponseEntity.ok() : ResponseEntity.status(HttpStatus.CREATED);
        if (r.replayed()) {
            b.header("Idempotency-Replayed", "true");
        }
        return b.body(r.entry());
    }

    @RestControllerAdvice
    static class Problems extends ResponseEntityExceptionHandler {

        @ExceptionHandler(LedgerException.class)
        ResponseEntity<ProblemDetail> ledger(LedgerException e) {
            ProblemDetail pd = ProblemDetail.forStatusAndDetail(e.kind().status(), e.getMessage());
            pd.setType(URI.create("https://github.com/VirkUsman/settlement-engine/problems/" + e.kind().slug()));
            pd.setTitle(e.kind().name().replace('_', ' ').toLowerCase());
            pd.setProperty("code", e.kind().name());
            return ResponseEntity.status(e.kind().status()).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(pd);
        }

        @ExceptionHandler(jakarta.validation.ConstraintViolationException.class)
        ResponseEntity<ProblemDetail> constraint(jakarta.validation.ConstraintViolationException e) {
            ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
            pd.setTitle("validation failed");
            return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_PROBLEM_JSON).body(pd);
        }
    }
}
