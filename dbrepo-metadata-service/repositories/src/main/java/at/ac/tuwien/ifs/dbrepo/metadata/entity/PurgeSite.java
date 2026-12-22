package at.ac.tuwien.ifs.dbrepo.metadata.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;

import java.sql.Types;
import java.time.Instant;
import java.util.UUID;

/** A site's immutable resource mapping and most recent durable acknowledgement. */
@Embeddable
@Getter
@NoArgsConstructor
public class PurgeSite {
    public enum Phase { WAITING, PREPARED, COMPLETED }

    @Column(name = "site_url", nullable = false, length = 512)
    private String site;
    @JdbcTypeCode(Types.VARCHAR)
    private UUID siteDatabaseId;
    @JdbcTypeCode(Types.VARCHAR)
    private UUID siteTableId;
    @Enumerated(EnumType.STRING)
    private Phase phase;
    private Instant acknowledgedAt;
    @Column(length = 255)
    private String detail;

    public PurgeSite(String site, UUID db, UUID table) {
        this.site = site;
        this.siteDatabaseId = db;
        this.siteTableId = table;
        this.phase = Phase.WAITING;
    }

    public void acknowledge(Phase received, String detail) {
        if (received.ordinal() < phase.ordinal()) {
            throw new IllegalStateException("Participant lost durable purge state");
        }
        if (received != phase) acknowledgedAt = Instant.now();
        phase = received;
        this.detail = detail == null ? null : detail.substring(0, Math.min(255, detail.length()));
    }
}
