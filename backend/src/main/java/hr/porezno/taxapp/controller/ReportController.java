package hr.porezno.taxapp.controller;

import hr.porezno.taxapp.dto.ManualTransactionRequest;
import hr.porezno.taxapp.dto.SimulationRequest;
import hr.porezno.taxapp.dto.SplitRequest;
import hr.porezno.taxapp.dto.TaxReportResponse;
import hr.porezno.taxapp.model.BrokerType;
import hr.porezno.taxapp.model.Transaction;
import hr.porezno.taxapp.model.TransactionType;
import hr.porezno.taxapp.parser.ParseResult;
import hr.porezno.taxapp.parser.ParserResolver;
import hr.porezno.taxapp.parser.StatementParser;
import hr.porezno.taxapp.repository.TransactionRepository;
import hr.porezno.taxapp.service.FifoMatchingService;
import hr.porezno.taxapp.service.RevolutOverlapDetector;
import hr.porezno.taxapp.service.SellSimulationService;
import hr.porezno.taxapp.service.TaxReportService;
import hr.porezno.taxapp.service.UploadService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api/reports")
public class ReportController {

    private final ParserResolver parserResolver;
    private final TransactionRepository transactionRepository;
    private final TaxReportService taxReportService;
    private final UploadService uploadService;
    private final RevolutOverlapDetector revolutOverlapDetector;
    private final SellSimulationService sellSimulationService;

    public ReportController(ParserResolver parserResolver,
                            TransactionRepository transactionRepository,
                            TaxReportService taxReportService,
                            UploadService uploadService,
                            RevolutOverlapDetector revolutOverlapDetector,
                            SellSimulationService sellSimulationService) {
        this.parserResolver = parserResolver;
        this.transactionRepository = transactionRepository;
        this.taxReportService = taxReportService;
        this.uploadService = uploadService;
        this.revolutOverlapDetector = revolutOverlapDetector;
        this.sellSimulationService = sellSimulationService;
    }

    /**
     * Uploada novi izvjestaj, sprema samo transakcije koje jos ne postoje u bazi
     * (dedup po externalId), biljezi upload (razdoblje, broj redaka) i zatim radi
     * obracun nad CIJELOM povijescu iz baze.
     *
     * Namjerno NIJE @Transactional: parsiranje ukljucuje HTTP pozive prema HNB-u
     * i ne smije drzati DB transakciju otvorenom; spremanje (UploadService) je
     * zasebna transakcija.
     */
    @PostMapping("/upload")
    public ResponseEntity<?> upload(@RequestParam("file") MultipartFile file,
                                    @RequestParam("broker") BrokerType broker) {
        if (file.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Datoteka je prazna."));
        }
        String originalName = file.getOriginalFilename() != null ? file.getOriginalFilename() : "";
        String filename = originalName.toLowerCase();

        try {
            StatementParser parser = parserResolver.resolve(broker, filename);
            ParseResult parseResult = parser.parse(file.getInputStream());

            List<ParseResult.SkippedRow> skipped = new ArrayList<>(parseResult.getSkippedRows());
            List<Transaction> parsed = rejectUnconverted(parseResult.getTransactions(), skipped);

            if (parsed.isEmpty()) {
                String hint = skipped.isEmpty()
                        ? ""
                        : " (" + skipped.size() + " redaka je izgledalo kao transakcija ali nije prihvaceno - vidi razloge u karanteni.)";
                return ResponseEntity.badRequest().body(Map.of(
                        "error", "Nije prepoznata nijedna valjana transakcija (kupnja, prodaja, dividenda, kamata) u datoteci. "
                                + "Provjerite je li ovo ispravan export za odabranog brokera (" + broker + ")." + hint
                ));
            }

            if (broker == BrokerType.REVOLUT) {
                List<RevolutOverlapDetector.Overlap> overlaps =
                        revolutOverlapDetector.find(parsed, transactionRepository.findAllByBroker(BrokerType.REVOLUT));
                if (!overlaps.isEmpty()) {
                    return ResponseEntity.badRequest().body(Map.of("error",
                            "Upload odbijen: ove prodaje/dividende vec su ucitane iz drugog Revolut exporta ("
                                    + RevolutOverlapDetector.summarize(overlaps) + "). Tax Report i povijest transakcija "
                                    + "opisuju iste prodaje, pa bi se brojale dvaput. Za isto razdoblje koristi samo jedan "
                                    + "format: ponisti raniji upload u povijesti uploadova ili uploadaj export za razdoblje "
                                    + "koje se ne preklapa."));
                }
            }

            UploadService.ImportResult imported = uploadService.importBatch(broker, originalName, parseResult, parsed, skipped.size());
            return buildResponse(parsed.size(), imported.newlyImported(), skipped);

        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.internalServerError().body(Map.of("error", "Greska pri citanju datoteke: " + e.getMessage()));
        }
    }

    /** Ponistava jedan upload: brise transakcije koje nisu i u nekom drugom uploadu. */
    @DeleteMapping("/uploads/{id}")
    public ResponseEntity<?> deleteUpload(@PathVariable Long id) {
        try {
            uploadService.deleteBatch(id);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(404).body(Map.of("error", e.getMessage()));
        }
        return buildResponse(0, 0, List.of());
    }

    /** "Sto ako prodam": porez za zamisljenu prodaju dijela otvorene pozicije. Nista se ne sprema. */
    @PostMapping("/simulate")
    public ResponseEntity<?> simulate(@Valid @RequestBody SimulationRequest req) {
        try {
            return ResponseEntity.ok(sellSimulationService.simulate(
                    transactionRepository.findAllByOrderByDateTimeAsc(), req, TaxReportService.today()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    /** Rucni unos splita (npr. iz karantene): mijenja kolicinu i nabavnu cijenu otvorenih kupnji u FIFO-u. */
    @PostMapping("/splits")
    public ResponseEntity<?> addSplit(@Valid @RequestBody SplitRequest req) {
        String isin = blankToNull(req.isin());
        String ticker = blankToNull(req.ticker());
        if (isin == null && ticker == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "Upisi ISIN ili ticker papira."));
        }
        if (req.newShares().compareTo(req.oldShares()) == 0) {
            return ResponseEntity.badRequest().body(Map.of("error", "Omjer splita ne moze biti 1:1."));
        }
        if (req.date().isAfter(TaxReportService.today())) {
            return ResponseEntity.badRequest().body(Map.of("error", "Datum splita ne smije biti u buducnosti."));
        }
        // Split mora pogoditi isti FIFO kljuc kao kupnje (ISIN, inace ticker) - zato ISIN i ticker
        // preuzimamo tocno kako su spremljeni u kupnji tog papira kod tog brokera.
        String pool = FifoMatchingService.poolOf(req.broker());
        Transaction match = transactionRepository.findAllByOrderByDateTimeAsc().stream()
                .filter(t -> t.getType() == TransactionType.BUY && t.getLotGroupKey() == null)
                .filter(t -> pool.equals(FifoMatchingService.poolOf(t.getBroker())))
                .filter(t -> !t.getDateTime().toLocalDate().isAfter(req.date()))
                .filter(t -> isin != null ? isin.equalsIgnoreCase(t.getIsin()) : ticker.equalsIgnoreCase(t.getTicker()))
                .findFirst().orElse(null);
        if (match == null) {
            return ResponseEntity.badRequest().body(Map.of("error",
                    "Nema kupnje papira " + (isin != null ? isin : ticker) + " kod brokera " + req.broker()
                            + " prije " + req.date() + " - split ne bi imao na sto djelovati. Provjeri ISIN/ticker i datum."));
        }
        String name = blankToNull(req.name());
        transactionRepository.save(Transaction.builder()
                .externalId("MANUAL:SPLIT:" + UUID.randomUUID())
                .broker(req.broker())
                .dateTime(req.date().atStartOfDay())
                .type(TransactionType.SPLIT)
                .isin(match.getIsin())
                .ticker(match.getTicker())
                .name(name != null ? name : "Split " + req.newShares().stripTrailingZeros().toPlainString()
                        + ":" + req.oldShares().stripTrailingZeros().toPlainString())
                .splitNew(req.newShares())
                .splitOld(req.oldShares())
                .currency("EUR")
                .exchangeRateToEur(BigDecimal.ONE)
                .build());
        return buildResponse(0, 0, List.of());
    }

    /** Rucni unos jedne kupnje/prodaje (npr. BTC kupljen izvan Strikea). */
    @PostMapping("/transactions")
    public ResponseEntity<?> addManual(@Valid @RequestBody ManualTransactionRequest req) {
        if (req.type() != TransactionType.BUY && req.type() != TransactionType.SELL) {
            return ResponseEntity.badRequest().body(Map.of("error", "Rucni unos podrzava samo BUY ili SELL."));
        }
        if (req.dateTime().isAfter(LocalDateTime.now().plusDays(1))) {
            return ResponseEntity.badRequest().body(Map.of("error", "Datum transakcije ne smije biti u buducnosti."));
        }
        String ticker = req.ticker().trim().toUpperCase();
        BigDecimal price = req.totalEur().divide(req.quantity(), 8, java.math.RoundingMode.HALF_UP);

        transactionRepository.save(Transaction.builder()
                .externalId("MANUAL:" + UUID.randomUUID())
                .broker(req.broker())
                .dateTime(req.dateTime())
                .type(req.type())
                .isin(req.isin() == null || req.isin().isBlank() ? null : req.isin().trim())
                .ticker(ticker)
                .name(ticker)
                .quantity(req.quantity())
                .pricePerShare(price)
                .currency("EUR")
                .exchangeRateToEur(BigDecimal.ONE)
                .feesEur(BigDecimal.ZERO)
                .totalEur(req.totalEur())
                .build());
        return buildResponse(1, 1, List.of());
    }

    /** Brise JEDNU transakciju (npr. pogresan rucni unos). */
    @DeleteMapping("/transactions/{id}")
    public ResponseEntity<?> deleteTransaction(@PathVariable Long id) {
        if (!transactionRepository.existsById(id)) {
            return ResponseEntity.notFound().build();
        }
        transactionRepository.deleteById(id);
        return buildResponse(0, 0, List.of());
    }

    /** Brise SVE spremljene transakcije i uploadove (svih brokera) - za ponovni uvoz od nule. Tecajevi (kes) ostaju. */
    @DeleteMapping("/transactions")
    public ResponseEntity<?> deleteAllTransactions() {
        uploadService.deleteEverything();
        return buildResponse(0, 0, List.of());
    }

    @GetMapping("/summary")
    public ResponseEntity<?> summary() {
        return buildResponse(0, 0, List.of());
    }

    /**
     * Transakcije kojima HNB konverzija nije uspjela (exchangeRateToEur == 0, iznos je SIROV)
     * se NE spremaju - umjesto da tiho iskrive poreznu osnovicu idu u karantenu. Ako je
     * transakcija dio pred-uparenog lota (lotGroupKey), odbacuje se cijeli par.
     */
    private List<Transaction> rejectUnconverted(List<Transaction> parsed, List<ParseResult.SkippedRow> skipped) {
        Set<String> badGroups = new HashSet<>();
        for (Transaction tx : parsed) {
            if (isUnconverted(tx) && tx.getLotGroupKey() != null) badGroups.add(tx.getLotGroupKey());
        }
        List<Transaction> ok = new ArrayList<>();
        for (Transaction tx : parsed) {
            boolean bad = isUnconverted(tx) || (tx.getLotGroupKey() != null && badGroups.contains(tx.getLotGroupKey()));
            if (!bad) {
                ok.add(tx);
                continue;
            }
            skipped.add(new ParseResult.SkippedRow(tx.getSourceRowIndex(),
                    tx.getType() + " " + tx.getTicker() + " " + tx.getDateTime() + " " + tx.getCurrency(),
                    "HNB konverzija " + tx.getCurrency() + " -> EUR nije uspjela (API nedostupan, nepoznat tecaj, "
                            + "ili datum prije 2023. kad HNB EUR-lista ne postoji). Transakcija NIJE spremljena - "
                            + "ponovi upload kasnije ili je unesi rucno u EUR."));
        }
        return ok;
    }

    private boolean isUnconverted(Transaction tx) {
        return tx.getExchangeRateToEur() != null && tx.getExchangeRateToEur().signum() == 0;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private ResponseEntity<?> buildResponse(int parsedThisUploadCount, int newlyImported, List<ParseResult.SkippedRow> skippedRows) {
        TaxReportService.Report r = taxReportService.buildFromFullHistory();
        return ResponseEntity.ok(new TaxReportResponse(
                parsedThisUploadCount,
                newlyImported,
                r.transactions().size(),
                r.transactions(),
                r.matchedLots(),
                r.taxYearSummaries(),
                r.taxYearSummariesByBroker(),
                r.joppdSummaries(),
                r.warnings(),
                skippedRows,
                r.uploads(),
                r.coverage(),
                r.openPositions(),
                r.capitalIncome()
        ));
    }
}
