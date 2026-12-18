package hr.porezno.taxapp.parser;

import hr.porezno.taxapp.model.Transaction;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * Rezultat parsiranja jedne datoteke: uspjesno parsirane transakcije PLUS
 * "karantena" - redci koje parser nije uspio razumjeti (ili im nedostaje
 * obavezno polje), s razlogom. Za razliku od namjerno filtriranih redaka
 * (npr. Deposit/Withdrawal kod Trading212 - to legitimno nisu transakcije
 * koje nas zanimaju), karantena su redci koji IZGLEDAJU kao transakcija ali
 * nesto s njima nije u redu - korisnik ih treba vidjeti da zna da porezna
 * osnovica moze biti nepotpuna.
 *
 * Parser uz to biljezi raspon datuma SVIH redaka koje je vidio (i onih koje
 * preskace, npr. uplate) - to je razdoblje koje datoteka pokriva, za pregled
 * pokrivenosti po brokeru (vidi UploadService/CoverageService).
 */
public class ParseResult {

    private final List<Transaction> transactions;
    private final List<SkippedRow> skippedRows;
    private LocalDate periodFrom;
    private LocalDate periodTo;
    private String sourceFormat;

    public ParseResult() {
        this.transactions = new ArrayList<>();
        this.skippedRows = new ArrayList<>();
    }

    public void addTransaction(Transaction tx) {
        transactions.add(tx);
    }

    public void addSkipped(int rowIndex, String rawContent, String reason) {
        skippedRows.add(new SkippedRow(rowIndex, rawContent, reason, null));
    }

    /** Karantena za korporativnu akciju (split i sl.) s podacima za brzi rucni unos u sucelju. */
    public void addSkippedCorporateAction(int rowIndex, String rawContent, String reason, CorporateActionHint hint) {
        skippedRows.add(new SkippedRow(rowIndex, rawContent, reason, hint));
    }

    /** Prosiruje raspon datuma koje datoteka pokriva. */
    public void observeDate(LocalDate date) {
        if (date == null) return;
        if (periodFrom == null || date.isBefore(periodFrom)) periodFrom = date;
        if (periodTo == null || date.isAfter(periodTo)) periodTo = date;
    }

    public List<Transaction> getTransactions() {
        return transactions;
    }

    public List<SkippedRow> getSkippedRows() {
        return skippedRows;
    }

    public LocalDate getPeriodFrom() {
        return periodFrom;
    }

    public LocalDate getPeriodTo() {
        return periodTo;
    }

    /** Npr. "TRADING212_CSV", "REVOLUT_TAX_REPORT", "REVOLUT_HISTORY"; null ako parser ne razlikuje formate. */
    public String getSourceFormat() {
        return sourceFormat;
    }

    public void setSourceFormat(String sourceFormat) {
        this.sourceFormat = sourceFormat;
    }

    /**
     * @param corporateAction ako nije null, redak je korporativna akcija (npr. split) koju korisnik
     *                        moze odmah unijeti rucno - sucelje iz ovoga popunjava obrazac.
     */
    public record SkippedRow(int rowIndex, String rawContent, String reason, CorporateActionHint corporateAction) {
        public SkippedRow(int rowIndex, String rawContent, String reason) {
            this(rowIndex, rawContent, reason, null);
        }
    }

    public record CorporateActionHint(String isin, String ticker, String name, LocalDate date) {}
}
