package hr.porezno.taxapp.service;

import hr.porezno.taxapp.dto.UploadBatchDto;
import hr.porezno.taxapp.model.BrokerType;
import hr.porezno.taxapp.model.Transaction;
import hr.porezno.taxapp.model.UploadBatch;
import hr.porezno.taxapp.parser.ParseResult;
import hr.porezno.taxapp.repository.TransactionRepository;
import hr.porezno.taxapp.repository.UploadBatchRepository;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Spremanje uploada kao "paketa" i njegovo ponistavanje.
 *
 * Svaki upload se veze (tablica upload_transactions) sa SVIM transakcijama iz
 * datoteke, i s onima koje su vec bile spremljene iz ranijeg uploada. Zato
 * ponistavanje uploada brise samo transakcije koje nijedan drugi upload ne
 * sadrzi - preklapajuci exporti se medusobno ne kvare.
 */
@Service
public class UploadService {

    /** Trading212 export se zove npr. "from_2025-01-01_to_2025-12-31_XYZ.csv" - to je tocno razdoblje exporta. */
    private static final Pattern PERIOD_IN_NAME = Pattern.compile("(?i)from_(\\d{4}-\\d{2}-\\d{2})_to_(\\d{4}-\\d{2}-\\d{2})");
    private static final int CHUNK = 1000;

    private final TransactionRepository transactionRepository;
    private final UploadBatchRepository uploadBatchRepository;
    private final NamedParameterJdbcTemplate jdbc;

    public UploadService(TransactionRepository transactionRepository,
                         UploadBatchRepository uploadBatchRepository,
                         NamedParameterJdbcTemplate jdbc) {
        this.transactionRepository = transactionRepository;
        this.uploadBatchRepository = uploadBatchRepository;
        this.jdbc = jdbc;
    }

    public record ImportResult(UploadBatch batch, int newlyImported, int enriched) {}

    /**
     * Sprema nove transakcije (dedup po externalId, i prema bazi i unutar datoteke), dopunjuje vec
     * spremljene podacima koje raniji import nije imao (porez po odbitku), biljezi upload i povezuje ga
     * sa svim transakcijama iz datoteke.
     */
    @Transactional
    public ImportResult importBatch(BrokerType broker, String fileName, ParseResult parseResult,
                                    List<Transaction> parsed, int skippedCount) {
        Set<String> ids = parsed.stream().map(Transaction::getExternalId).collect(Collectors.toCollection(LinkedHashSet::new));
        Map<String, Transaction> existing = new HashMap<>();
        for (List<String> chunk : chunks(new ArrayList<>(ids))) {
            transactionRepository.findByExternalIdIn(chunk).forEach(t -> existing.put(t.getExternalId(), t));
        }

        Set<String> seen = new HashSet<>();
        List<Transaction> toSave = new ArrayList<>();
        int enriched = 0;
        for (Transaction tx : parsed) {
            Transaction stored = existing.get(tx.getExternalId());
            if (stored != null) {
                if (stored.getWithholdingTaxEur() == null && tx.getWithholdingTaxEur() != null) {
                    stored.setWithholdingTaxEur(tx.getWithholdingTaxEur()); // managed entitet - sprema se na commit
                    enriched++;
                }
            } else if (seen.add(tx.getExternalId())) {
                toSave.add(tx);
            }
        }
        transactionRepository.saveAll(toSave);
        transactionRepository.flush();

        LocalDate[] period = period(fileName, parseResult, parsed);
        UploadBatch batch = new UploadBatch();
        batch.setBroker(broker);
        batch.setFileName(fileName == null || fileName.isBlank() ? null : truncate(fileName, 255));
        batch.setUploadedAt(LocalDateTime.now());
        batch.setPeriodFrom(period[0]);
        batch.setPeriodTo(period[1]);
        batch.setSourceFormat(parseResult.getSourceFormat() != null ? parseResult.getSourceFormat() : broker.name());
        batch.setParsedCount(parsed.size());
        batch.setImportedCount(toSave.size());
        batch.setSkippedCount(skippedCount);
        uploadBatchRepository.saveAndFlush(batch);

        for (List<String> chunk : chunks(new ArrayList<>(ids))) {
            jdbc.update("INSERT INTO upload_transactions (upload_id, transaction_id) "
                            + "SELECT :uploadId, id FROM transactions WHERE external_id IN (:ids) ON CONFLICT DO NOTHING",
                    new MapSqlParameterSource().addValue("uploadId", batch.getId()).addValue("ids", chunk));
        }
        return new ImportResult(batch, toSave.size(), enriched);
    }

    /** Ponistava upload: brise transakcije koje su SAMO u njemu, pa sam upload. Vraca broj obrisanih transakcija. */
    @Transactional
    public int deleteBatch(long uploadId) {
        if (!uploadBatchRepository.existsById(uploadId)) {
            throw new IllegalArgumentException("Upload " + uploadId + " ne postoji.");
        }
        MapSqlParameterSource p = new MapSqlParameterSource("id", uploadId);
        int deleted = jdbc.update("DELETE FROM transactions t "
                + "WHERE EXISTS (SELECT 1 FROM upload_transactions ut WHERE ut.transaction_id = t.id AND ut.upload_id = :id) "
                + "AND NOT EXISTS (SELECT 1 FROM upload_transactions ut WHERE ut.transaction_id = t.id AND ut.upload_id <> :id)", p);
        jdbc.update("DELETE FROM uploads WHERE id = :id", p);
        return deleted;
    }

    /** Brise sve transakcije i sve uploadove (tecajevi ostaju). */
    @Transactional
    public void deleteEverything() {
        jdbc.update("DELETE FROM upload_transactions", new MapSqlParameterSource());
        jdbc.update("DELETE FROM uploads", new MapSqlParameterSource());
        transactionRepository.deleteAllInBatch();
    }

    @Transactional(readOnly = true)
    public List<UploadBatchDto> listUploads() {
        return jdbc.query("SELECT u.*, "
                        + "(SELECT count(*) FROM upload_transactions ut WHERE ut.upload_id = u.id) AS linked_count, "
                        + "(SELECT count(*) FROM upload_transactions ut WHERE ut.upload_id = u.id AND NOT EXISTS "
                        + "  (SELECT 1 FROM upload_transactions o WHERE o.transaction_id = ut.transaction_id AND o.upload_id <> u.id)"
                        + ") AS exclusive_count "
                        + "FROM uploads u ORDER BY u.uploaded_at DESC, u.id DESC",
                new MapSqlParameterSource(),
                (rs, i) -> new UploadBatchDto(
                        rs.getLong("id"),
                        BrokerType.valueOf(rs.getString("broker")),
                        rs.getString("file_name"),
                        rs.getTimestamp("uploaded_at").toLocalDateTime(),
                        rs.getDate("period_from") == null ? null : rs.getDate("period_from").toLocalDate(),
                        rs.getDate("period_to") == null ? null : rs.getDate("period_to").toLocalDate(),
                        rs.getString("source_format"),
                        rs.getInt("parsed_count"),
                        rs.getInt("imported_count"),
                        rs.getInt("skipped_count"),
                        rs.getInt("linked_count"),
                        rs.getInt("exclusive_count")));
    }

    /** Razdoblje uploada: iz imena datoteke (ako ga sadrzi), prosireno datumima koje je parser vidio. */
    static LocalDate[] period(String fileName, ParseResult parseResult, List<Transaction> parsed) {
        LocalDate from = parseResult.getPeriodFrom();
        LocalDate to = parseResult.getPeriodTo();
        if (from == null) {
            // Parser ne biljezi datume (npr. Strike/IBKR) - raspon datuma spremljenih transakcija.
            for (Transaction tx : parsed) {
                LocalDate d = tx.getDateTime().toLocalDate();
                if (from == null || d.isBefore(from)) from = d;
                if (to == null || d.isAfter(to)) to = d;
            }
        }
        if (fileName != null) {
            Matcher m = PERIOD_IN_NAME.matcher(fileName);
            if (m.find()) {
                try {
                    LocalDate nameFrom = LocalDate.parse(m.group(1));
                    LocalDate nameTo = LocalDate.parse(m.group(2));
                    if (!nameTo.isBefore(nameFrom)) {
                        from = from == null || nameFrom.isBefore(from) ? nameFrom : from;
                        to = to == null || nameTo.isAfter(to) ? nameTo : to;
                    }
                } catch (DateTimeParseException ignored) {
                    // ime samo slici na uzorak - ostaje raspon iz sadrzaja
                }
            }
        }
        return new LocalDate[]{from, to};
    }

    private static <T> List<List<T>> chunks(List<T> list) {
        List<List<T>> out = new ArrayList<>();
        for (int i = 0; i < list.size(); i += CHUNK) {
            out.add(list.subList(i, Math.min(list.size(), i + CHUNK)));
        }
        return out;
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
