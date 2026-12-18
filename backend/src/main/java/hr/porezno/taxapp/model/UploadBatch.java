package hr.porezno.taxapp.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * Jedan upload datoteke (tablica "uploads"). Veza s transakcijama je u tablici
 * upload_transactions (M:N, vidi UploadService) jer se ista transakcija moze
 * naci u vise preklapajucih exporta.
 *
 * periodFrom/periodTo = razdoblje koje datoteka pokriva (iz imena datoteke,
 * npr. Trading212 "from_2025-01-01_to_2025-12-31", inace raspon datuma svih
 * redaka u datoteci) - koristi se za pregled pokrivenosti po brokeru.
 */
@Entity
@Table(name = "uploads")
public class UploadBatch {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private BrokerType broker;

    @Column(name = "file_name")
    private String fileName;

    @Column(name = "uploaded_at", nullable = false)
    private LocalDateTime uploadedAt;

    @Column(name = "period_from")
    private LocalDate periodFrom;

    @Column(name = "period_to")
    private LocalDate periodTo;

    @Column(name = "source_format", length = 32)
    private String sourceFormat;

    @Column(name = "parsed_count", nullable = false)
    private int parsedCount;

    @Column(name = "imported_count", nullable = false)
    private int importedCount;

    @Column(name = "skipped_count", nullable = false)
    private int skippedCount;

    public UploadBatch() {
    }

    public Long getId() { return id; }
    public BrokerType getBroker() { return broker; }
    public String getFileName() { return fileName; }
    public LocalDateTime getUploadedAt() { return uploadedAt; }
    public LocalDate getPeriodFrom() { return periodFrom; }
    public LocalDate getPeriodTo() { return periodTo; }
    public String getSourceFormat() { return sourceFormat; }
    public int getParsedCount() { return parsedCount; }
    public int getImportedCount() { return importedCount; }
    public int getSkippedCount() { return skippedCount; }

    public void setId(Long v) { this.id = v; }
    public void setBroker(BrokerType v) { this.broker = v; }
    public void setFileName(String v) { this.fileName = v; }
    public void setUploadedAt(LocalDateTime v) { this.uploadedAt = v; }
    public void setPeriodFrom(LocalDate v) { this.periodFrom = v; }
    public void setPeriodTo(LocalDate v) { this.periodTo = v; }
    public void setSourceFormat(String v) { this.sourceFormat = v; }
    public void setParsedCount(int v) { this.parsedCount = v; }
    public void setImportedCount(int v) { this.importedCount = v; }
    public void setSkippedCount(int v) { this.skippedCount = v; }
}
