package hr.porezno.taxapp.service;

import hr.porezno.taxapp.dto.BrokerCoverageDto;
import hr.porezno.taxapp.dto.CapitalIncomeYearDto;
import hr.porezno.taxapp.dto.JoppdYearSummaryDto;
import hr.porezno.taxapp.dto.OpenPositionDto;
import hr.porezno.taxapp.dto.UploadBatchDto;
import hr.porezno.taxapp.model.BrokerType;
import hr.porezno.taxapp.model.MatchedLot;
import hr.porezno.taxapp.model.TaxYearSummary;
import hr.porezno.taxapp.model.Transaction;
import hr.porezno.taxapp.repository.TransactionRepository;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * Jedino mjesto na kojem se cijela povijest iz baze pretvara u porezni
 * izvjestaj (FIFO -> porez -> JOPPD, dividende/kamate, otvorene pozicije,
 * pokrivenost uploadova + upozorenja). Koriste ga i ReportController i
 * ExportController, da se pipeline ne duplicira.
 */
@Service
public class TaxReportService {

    static final ZoneId ZAGREB = ZoneId.of("Europe/Zagreb");

    public record Report(
            List<Transaction> transactions,
            List<MatchedLot> matchedLots,
            List<TaxYearSummary> taxYearSummaries,
            Map<BrokerType, List<TaxYearSummary>> taxYearSummariesByBroker,
            List<JoppdYearSummaryDto> joppdSummaries,
            List<String> warnings,
            List<UploadBatchDto> uploads,
            List<BrokerCoverageDto> coverage,
            List<OpenPositionDto> openPositions,
            List<CapitalIncomeYearDto> capitalIncome
    ) {}

    private final TransactionRepository transactionRepository;
    private final FifoMatchingService fifoMatchingService;
    private final TaxCalculationService taxCalculationService;
    private final JoppdExportService joppdExportService;
    private final UploadService uploadService;
    private final CoverageService coverageService;
    private final PortfolioService portfolioService;
    private final CapitalIncomeService capitalIncomeService;
    private final RevolutOverlapDetector revolutOverlapDetector;

    public TaxReportService(TransactionRepository transactionRepository,
                            FifoMatchingService fifoMatchingService,
                            TaxCalculationService taxCalculationService,
                            JoppdExportService joppdExportService,
                            UploadService uploadService,
                            CoverageService coverageService,
                            PortfolioService portfolioService,
                            CapitalIncomeService capitalIncomeService,
                            RevolutOverlapDetector revolutOverlapDetector) {
        this.transactionRepository = transactionRepository;
        this.fifoMatchingService = fifoMatchingService;
        this.taxCalculationService = taxCalculationService;
        this.joppdExportService = joppdExportService;
        this.uploadService = uploadService;
        this.coverageService = coverageService;
        this.portfolioService = portfolioService;
        this.capitalIncomeService = capitalIncomeService;
        this.revolutOverlapDetector = revolutOverlapDetector;
    }

    public static LocalDate today() {
        return LocalDate.now(ZAGREB);
    }

    public Report buildFromFullHistory() {
        List<Transaction> all = transactionRepository.findAllByOrderByDateTimeAsc();
        FifoMatchingService.MatchResult match = fifoMatchingService.matchWithDiagnostics(all);

        List<TaxYearSummary> summaries = taxCalculationService.calculate(match.lots());
        var byBroker = taxCalculationService.calculateByBroker(match.lots());
        List<JoppdYearSummaryDto> joppd = joppdExportService.buildSummaries(summaries);

        List<UploadBatchDto> uploads = uploadService.listUploads();
        List<BrokerCoverageDto> coverage = coverageService.build(uploads);
        List<OpenPositionDto> positions = portfolioService.build(match.openPositions(), all, today());
        List<CapitalIncomeYearDto> capitalIncome = capitalIncomeService.calculate(all);

        return new Report(all, match.lots(), summaries, byBroker, joppd,
                buildWarnings(all, match.shortfalls(), coverage),
                uploads, coverage, positions, capitalIncome);
    }

    List<String> buildWarnings(List<Transaction> transactions, List<FifoMatchingService.Shortfall> shortfalls,
                               List<BrokerCoverageDto> coverage) {
        List<String> warnings = new ArrayList<>();

        for (FifoMatchingService.Shortfall s : shortfalls) {
            String where = "CRYPTO".equals(s.pool()) ? "kripto portfelju" : "kod brokera " + s.pool();
            BrokerCoverageDto brokerCoverage = coverage.stream()
                    .filter(c -> String.valueOf(c.broker()).equals(s.pool()))
                    .findFirst().orElse(null);
            warnings.add("Prodaja " + s.instrument() + " (" + s.sellDate().toLocalDate() + "): za " + s.quantity()
                    + " jedinica nema evidentirane kupnje " + where + ". Ta kolicina NIJE ukljucena u obracun pa je "
                    + "porezna osnovica nepotpuna." + coverageService.shortfallHint(brokerCoverage, s.sellDate().toLocalDate())
                    + " Ako je papir prenesen od drugog brokera, unesi kupnju rucno.");
        }

        List<RevolutOverlapDetector.Overlap> overlaps = revolutOverlapDetector.find(transactions, transactions);
        if (!overlaps.isEmpty()) {
            warnings.add("Revolut: iste prodaje/dividende su ucitane i iz Tax Reporta i iz povijesti transakcija ("
                    + RevolutOverlapDetector.summarize(overlaps) + ") - broje se DVAPUT. Ponisti jedan od tih uploadova "
                    + "u povijesti uploadova.");
        }

        // exchangeRateToEur == ZERO je sentinel starijih uploada kad HNB konverzija nije uspjela
        // (novi uploadi takve retke vise ne spremaju, nego ih stavljaju u karantenu).
        List<Transaction> failed = transactions.stream()
                .filter(tx -> tx.getExchangeRateToEur() != null && tx.getExchangeRateToEur().signum() == 0)
                .toList();
        if (!failed.isEmpty()) {
            Set<String> currencies = failed.stream().map(Transaction::getCurrency)
                    .collect(Collectors.toCollection(TreeSet::new));
            warnings.add(failed.size() + " vec spremljenih transakcija u valutama " + String.join(", ", currencies)
                    + " ima SIROV (nekonvertiran) iznos jer HNB konverzija nije uspjela pri ranijem uploadu. "
                    + "Obrisi podatke i uploadaj ponovno kad je HNB dostupan.");
        }

        return warnings;
    }
}
