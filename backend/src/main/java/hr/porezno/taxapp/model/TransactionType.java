package hr.porezno.taxapp.model;

/**
 * Vrsta transakcije.
 *
 * BUY/SELL ulaze u FIFO uparivanje (porez na kapitalnu dobit, pravilo "2 godine").
 * DIVIDEND i INTEREST su dohodak od kapitala koji se oporezuje odvojeno (bez FIFO-a),
 * vidi CapitalIncomeService. SPLIT je rucno unesena korporativna akcija koja u FIFO-u
 * mijenja kolicinu i nabavnu cijenu po komadu otvorenih kupnji (datum stjecanja ostaje).
 */
public enum TransactionType {
    BUY,
    SELL,
    DIVIDEND,
    INTEREST,
    SPLIT,
    OTHER
}
