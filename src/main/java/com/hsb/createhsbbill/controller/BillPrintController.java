package com.hsb.createhsbbill.controller;

import com.hsb.createhsbbill.model.BillPrintFieldRow;
import com.hsb.createhsbbill.repository.BillPrintFieldRepository;
import com.hsb.createhsbbill.service.AccountNotPreparedException;
import com.hsb.createhsbbill.service.BillPrintService;
import com.hsb.createhsbbill.service.BillsAlreadyPreparedException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The createhsbbill API.
 *
 * Calculates the real bill for every account in the given area + bill
 * cycle, saves every field into the real area(code)cycle(cycle)prt table,
 * and returns the same rows in the response.
 */
@RestController
@RequestMapping("/createhsbbill")
public class BillPrintController {

    private final BillPrintService billPrintService;
    private final BillPrintFieldRepository billPrintFieldRepository;

    public BillPrintController(BillPrintService billPrintService,
                               BillPrintFieldRepository billPrintFieldRepository) {
        this.billPrintService = billPrintService;
        this.billPrintFieldRepository = billPrintFieldRepository;
    }

    /**
     * One-time (but safe to re-run) fix for prt2 tables created before the print-audit columns
     * (occurance/print_user/print_date/print_time) existed. New tables already get them from
     * BillPrintFieldRepository.createTable() - this just catches up every already-existing one.
     * Needs to be run once here, and once again against the real "59" production server when
     * this feature is rolled out there.
     */
    @PostMapping(value = "/migrate-audit-columns", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> migrateAuditColumns() {
        BillPrintFieldRepository.MigrationResult result = billPrintFieldRepository.migrateAuditColumns();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("migrated", result.migrated());
        body.put("alreadyUpToDate", result.alreadyUpToDate());
        return ResponseEntity.ok(body);
    }

    /**
     * Example call, once deployed:
     *   POST /createhsbbill/createhsbbill?areaCode=01&billCycle=368
     *
     * areaCode is kept as text (not a number) because area codes can have
     * a leading zero, e.g. "01" - exactly as gAreaCode is a string in the
     * old Delphi code (Global.pas).
     *
     * overwrite defaults to false: if bills were already prepared for this
     * area + cycle, this refuses to touch them and returns 409 instead,
     * telling the caller to pass overwrite=true to delete the old data and
     * redo it from scratch.
     */
    @PostMapping
    public ResponseEntity<?> createHsbBill(
            @RequestParam String areaCode,
            @RequestParam int billCycle,
            @RequestParam(defaultValue = "false") boolean overwrite,
            @RequestParam(required = false) String printedBy) {
        try {
            List<BillPrintFieldRow> rows =
                    billPrintService.generateAndSaveBill(areaCode, billCycle, overwrite, printedBy);
            return ResponseEntity.ok(rows);
        } catch (BillsAlreadyPreparedException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(errorMap(e.getMessage()));
        } catch (Exception e) {
            // This endpoint previously had no catch-all at all (unlike /account below), so any
            // other failure reached the caller as a bare 500 with zero detail - confirmed the
            // real cause of "Create Bills" showing a blank generic error page with no message.
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(errorMap(
                    "Failed to prepare bills for area " + areaCode + ", cycle " + billCycle + ": "
                            + e.getMessage()));
        }
    }

    /**
     * Regenerates just one account's bill, leaving every other account in the area/cycle
     * untouched. If anything goes wrong, the whole operation rolls back automatically
     * (BillPrintService.regenerateAccount is transactional) - the account's original bill is
     * left exactly as it was, and the error is reported back here.
     */
    @PostMapping("/account")
    public ResponseEntity<?> regenerateAccount(
            @RequestParam String areaCode,
            @RequestParam int billCycle,
            @RequestParam String accNbr,
            @RequestParam(required = false) String printedBy) {
        try {
            List<BillPrintFieldRow> rows =
                    billPrintService.regenerateAccount(areaCode, billCycle, accNbr, printedBy);
            return ResponseEntity.ok(rows);
        } catch (AccountNotPreparedException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(errorMap(e.getMessage()));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(errorMap(e.getMessage()));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(errorMap(
                    "Failed to regenerate account " + accNbr + ": " + e.getMessage()
                            + ". No changes were made - the account's previous bill is unchanged."));
        }
    }

    private Map<String, Object> errorMap(String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", false);
        body.put("message", message);
        return body;
    }
}
