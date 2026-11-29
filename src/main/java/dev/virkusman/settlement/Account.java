package dev.virkusman.settlement;

import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.UUID;

/**
 * An account with a denormalised balance. The balance moves by the amount of each posting:
 * up when the posting is on the account's normal side, down otherwise. The @Version column makes
 * two concurrent writers conflict instead of silently overwriting each other.
 */
@Entity
@Table(name = "accounts")
public class Account {

    @Id
    private UUID id;
    private String code;
    private String name;
    private String currency;
    @Convert(converter = SideConverter.class)
    @Column(name = "normal_side")
    private Side normalSide;
    @Column(name = "allow_negative")
    private boolean allowNegative;
    private long balance;
    @Version
    private Long version;
    @Column(name = "created_at", insertable = false, updatable = false)
    private Instant createdAt;

    protected Account() {
    }

    public Account(String code, String name, String currency, Side normalSide, boolean allowNegative) {
        this.id = UUID.randomUUID();
        this.code = code;
        this.name = name;
        this.currency = currency;
        this.normalSide = normalSide;
        this.allowNegative = allowNegative;
    }

    /** Signed effect of a posting on this account's balance. */
    public long delta(Side side, long amount) {
        return side == normalSide ? amount : -amount;
    }

    public void apply(long delta) {
        this.balance = Math.addExact(this.balance, delta);
    }

    public UUID getId() { return id; }
    public String getCode() { return code; }
    public String getName() { return name; }
    public String getCurrency() { return currency; }
    public Side getNormalSide() { return normalSide; }
    public boolean isAllowNegative() { return allowNegative; }
    public long getBalance() { return balance; }
    public Long getVersion() { return version; }
    public Instant getCreatedAt() { return createdAt; }
}
