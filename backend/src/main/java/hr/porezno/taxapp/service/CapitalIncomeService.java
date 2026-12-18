package hr.porezno.taxapp.service;

import hr.porezno.taxapp.dto.CapitalIncomeYearDto;
import hr.porezno.taxapp.dto.CapitalIncomeYearDto.DividendItem;
import hr.porezno.taxapp.model.BrokerType;
import hr.porezno.taxapp.model.Transaction;
import hr.porezno.taxapp.model.TransactionType;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Dohodak od kapitala koji nije kapitalna dobit: dividende i kamate, po godini primitka.
 *
 *  - Dividenda: porez 12% na bruto (neto + porez po odbitku). Porez placen u inozemstvu
 *    umanjuje hrvatski porez, najvise do iznosa hrvatskog poreza na tu dividendu.
 *  - Kamata: 12% na primljeni iznos, bez umanjenja.
 *
 * Ovo je PROCJENA za evidenciju: izuzeca, rokovi i nacin prijave (JOPPD) se ne
 * provjeravaju - vidi napomene koje se vracaju uz svaku godinu.
 */
@Service
public class CapitalIncomeService {

    private static final BigDecimal RATE = TaxCalculationService.TAX_RATE;

    public List<CapitalIncomeYearDto> calculate(List<Transaction> transactions) {
        Map<Integer, List<Transaction>> dividends = new TreeMap<>();
        Map<Integer, List<Transaction>> interest = new TreeMap<>();
        for (Transaction tx : transactions) {
            if (tx.getDateTime() == null || tx.getTotalEur() == null || isUnconverted(tx)) continue;
            int year = tx.getDateTime().getYear();
            if (tx.getType() == TransactionType.DIVIDEND) {
                dividends.computeIfAbsent(year, y -> new ArrayList<>()).add(tx);
            } else if (tx.getType() == TransactionType.INTEREST) {
                interest.computeIfAbsent(year, y -> new ArrayList<>()).add(tx);
            }
        }

        TreeMap<Integer, Boolean> years = new TreeMap<>();
        dividends.keySet().forEach(y -> years.put(y, true));
        interest.keySet().forEach(y -> years.put(y, true));

        List<CapitalIncomeYearDto> result = new ArrayList<>();
        for (int year : years.keySet()) {
            result.add(calculateYear(year, dividends.getOrDefault(year, List.of()), interest.getOrDefault(year, List.of())));
        }
        return result;
    }

    private CapitalIncomeYearDto calculateYear(int year, List<Transaction> dividendTxs, List<Transaction> interestTxs) {
        List<DividendItem> items = new ArrayList<>();
        BigDecimal net = BigDecimal.ZERO, wht = BigDecimal.ZERO, gross = BigDecimal.ZERO;
        BigDecimal hrTax = BigDecimal.ZERO, credit = BigDecimal.ZERO, due = BigDecimal.ZERO;
        int unknownWithholding = 0;

        for (Transaction tx : dividendTxs) {
            boolean known = tx.getWithholdingTaxEur() != null;
            if (!known) unknownWithholding++;
            BigDecimal itemNet = tx.getTotalEur().abs();
            BigDecimal itemWht = known ? tx.getWithholdingTaxEur().abs() : BigDecimal.ZERO;
            BigDecimal itemGross = itemNet.add(itemWht);
            BigDecimal itemHrTax = itemGross.multiply(RATE).setScale(4, RoundingMode.HALF_UP);
            BigDecimal itemCredit = itemWht.min(itemHrTax);
            BigDecimal itemDue = itemHrTax.subtract(itemCredit);

            items.add(new DividendItem(tx.getDateTime().toLocalDate(), tx.getBroker(), tx.getTicker(), tx.getIsin(),
                    tx.getName(), itemNet, itemWht, itemGross, itemHrTax, itemCredit, itemDue, known));
            net = net.add(itemNet);
            wht = wht.add(itemWht);
            gross = gross.add(itemGross);
            hrTax = hrTax.add(itemHrTax);
            credit = credit.add(itemCredit);
            due = due.add(itemDue);
        }

        Map<BrokerType, BigDecimal> interestByBroker = new EnumMap<>(BrokerType.class);
        BigDecimal interestTotal = BigDecimal.ZERO;
        for (Transaction tx : interestTxs) {
            interestByBroker.merge(tx.getBroker(), tx.getTotalEur(), BigDecimal::add);
            interestTotal = interestTotal.add(tx.getTotalEur());
        }
        interestByBroker.replaceAll((b, v) -> money(v));
        // Negativna ukupna kamata (npr. samo korekcije) nije dohodak.
        BigDecimal interestTax = interestTotal.max(BigDecimal.ZERO).multiply(RATE);

        List<String> notes = new ArrayList<>();
        if (unknownWithholding > 0) {
            notes.add(unknownWithholding + " dividendi nema podatak o porezu placenom u inozemstvu (npr. Revolut povijest "
                    + "transakcija) - uzet je primljeni iznos kao bruto, bez umanjenja za strani porez.");
        }
        if (!interestTxs.isEmpty()) {
            notes.add("Kamate su obracunate po stopi 12% bez ikakvih izuzeca - provjeri vrijedi li neko izuzece za tvoj slucaj.");
        }
        notes.add("Dohodak od kapitala iz inozemstva (dividende, kamate) prijavljuje i placa sam porezni obveznik - "
                + "nacin prijave (JOPPD) i rok provjeri na porezna-uprava.gov.hr.");

        BigDecimal dividendDue = money(due);
        BigDecimal interestDue = money(interestTax);
        return new CapitalIncomeYearDto(year, money(net), money(wht), money(gross), money(hrTax), money(credit),
                dividendDue, money(interestTotal), interestDue, dividendDue.add(interestDue),
                items, interestByBroker, notes);
    }

    private static boolean isUnconverted(Transaction tx) {
        return tx.getExchangeRateToEur() != null && tx.getExchangeRateToEur().signum() == 0;
    }

    private static BigDecimal money(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP);
    }
}
