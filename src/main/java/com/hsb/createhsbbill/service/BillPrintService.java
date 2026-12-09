package com.hsb.createhsbbill.service;

import com.hsb.createhsbbill.model.BillPrintFieldRow;
import com.hsb.createhsbbill.repository.BillPrintFieldRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * The createhsbbill API's main entry point: calculates the real bill data
 * for an area + bill cycle (BillCalculationService), saves every row into
 * the real area(code)cycle(cycle)prt table, and returns the same rows so
 * the caller can see exactly what was written - matching what madam asked
 * for: "insert AND return".
 *
 * Part 1's hardcoded test row has been fully replaced - nothing here is
 * made up any more.
 */
@Service
public class BillPrintService {

    private final BillCalculationService billCalculationService;
    private final BillPrintFieldRepository repository;

    public BillPrintService(BillCalculationService billCalculationService,
                             BillPrintFieldRepository repository) {
        this.billCalculationService = billCalculationService;
        this.repository = repository;
    }

    /**
     * Calculates and saves the whole bill for one area + bill cycle -
     * every account, every page, every field.
     *
     * The destination table (area(code)cycle(cycle)prt) is created
     * automatically the first time this area + cycle is prepared - it is
     * never there in advance. If bills were already prepared for this
     * area + cycle, this refuses to touch them unless overwrite is true,
     * in which case the old rows are deleted first and everything is
     * recalculated and reinserted from scratch.
     */
    public List<BillPrintFieldRow> generateAndSaveBill(String areaCode, int billCycle, boolean overwrite,
                                                        String printedBy) {
        String tableName = repository.tableNameFor(areaCode, billCycle);

        if (!repository.tableExists(tableName)) {
            repository.createTable(tableName);
        } else if (repository.hasRows(tableName)) {
            if (!overwrite) {
                throw new BillsAlreadyPreparedException(areaCode, billCycle);
            }
            repository.deleteAllRows(tableName);
        }

        try {
            // A fresh whole-area generate always starts occurance at 1 - every row is a brand new
            // insert (the table was just emptied above, or created for the first time).
            List<BillPrintFieldRow> rows = billCalculationService.generateBill(areaCode, billCycle, printedBy);
            for (BillPrintFieldRow row : rows) {
                repository.insert(tableName, row);
            }
            return rows;
        } catch (BillsAlreadyPreparedException | AccountNotPreparedException e) {
            throw e;
        } catch (Exception e) {
            // This whole pipeline (calculation + insert) previously had no catch-all at all, so
            // any failure reached the caller as a bare 500 with zero detail - the real exception
            // never showed up in any visible log either. Surfacing the real exception's own
            // class+message here is the only way to see why a prepare actually failed.
            throw new IllegalStateException("Failed to prepare bills for area " + areaCode + ", cycle "
                    + billCycle + ": " + e.getClass().getSimpleName() + ": " + e.getMessage(), e);
        }
    }

    /**
     * Regenerates just one account's bill, leaving every other account in the area/cycle
     * untouched - for when one account's data turned out to be wrong and the whole area
     * doesn't need to be redone. Reuses the account's existing invoice number instead of
     * generating a new one (which would otherwise collide with whichever account was first
     * in the original full-area run).
     *
     * The whole operation (delete old rows, recalculate, insert new rows) runs in a single
     * database transaction: if anything fails partway through - including the recalculation
     * itself - everything rolls back automatically and the account's original bill is left
     * exactly as it was, nothing is lost.
     */
    @Transactional
    public List<BillPrintFieldRow> regenerateAccount(String areaCode, int billCycle, String accNbr,
                                                      String printedBy) {
        String tableName = repository.tableNameFor(areaCode, billCycle);
        if (!repository.tableExists(tableName) || !repository.hasRowsForAccount(tableName, accNbr)) {
            throw new AccountNotPreparedException(areaCode, billCycle, accNbr);
        }

        String invoiceNbr = repository.findInvoiceNbr(tableName, accNbr);
        // Bumped by one from whatever this account was already at (1 after its first generate,
        // or a prior migrated/old row with no value yet, read as 0) - never reset to 1 here.
        int newOccurance = repository.findOccurance(tableName, accNbr) + 1;
        repository.deleteRowsForAccount(tableName, accNbr);

        List<BillPrintFieldRow> rows = billCalculationService.generateBillForAccount(
                areaCode, billCycle, accNbr, invoiceNbr, newOccurance, printedBy);
        if (rows.isEmpty()) {
            throw new IllegalStateException("No bill data could be calculated for account " + accNbr
                    + " in area " + areaCode + ", cycle " + billCycle + " (e.g. meter readings are missing).");
        }
        for (BillPrintFieldRow row : rows) {
            repository.insert(tableName, row);
        }
        return rows;
    }
}
