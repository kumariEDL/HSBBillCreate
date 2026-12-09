package com.hsb.createhsbbill.service;

import com.hsb.createhsbbill.model.*;
import com.hsb.createhsbbill.repository.*;
import com.hsb.createhsbbill.util.BillDateUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.*;

/**
 * The real bill calculation - the Java translation of
 * TBillPrint.bill_pint_from_table (BillPrint.pas, lines 622-1641), its
 * setup step IniPrintVal (lines 554-610), the page-count setup
 * NbrofSheetsPerArea (lines 1700-1743), and the extra fields added by the
 * override TMonthlyBill.bill_pint_from_table (fsHsb86.pas, lines 529-605).
 *
 * Every block below is commented with the exact original line numbers it
 * replaces, so it can be checked directly against BillPrint.pas.
 *
 * One interpretation worth confirming with madam: mtr_seq is read here as
 * "which physical meter SET at this installation" (an account with more
 * than one meter set gets one extra bill page per extra set) - this
 * matches how NbrofMtrSet/NbrofSheetsPerArea use it, but the original
 * code never states this in so many words.
 */
@Service
public class BillCalculationService {

    // Written into every row's report_type column. Was hardcoded as "Priyanka" (the original
    // Delphi program's own value) - now a config value (application.properties:
    // createhsbbill.report-type), so it can be changed again later without a code change.
    private final String reportType;

    private final ReadingRepository readingRepository;
    private final ReferenceDataRepository referenceDataRepository;
    private final TransactionRepository transactionRepository;
    private final TariffRepository tariffRepository;

    public BillCalculationService(ReadingRepository readingRepository,
                                   ReferenceDataRepository referenceDataRepository,
                                   TransactionRepository transactionRepository,
                                   TariffRepository tariffRepository,
                                   @Value("${createhsbbill.report-type}") String reportType) {
        this.readingRepository = readingRepository;
        this.referenceDataRepository = referenceDataRepository;
        this.transactionRepository = transactionRepository;
        this.tariffRepository = tariffRepository;
        this.reportType = reportType;
    }

    /**
     * The whole run, for one area + bill cycle - every field, for every
     * account, for every page. This is the equivalent of: BtnOkClick's
     * setup calls, then IniPrintVal, then the loop that calls
     * bill_pint_from_table once per sheet (fsHsb86.pas, PrintMnthlBills,
     * lines 607-696).
     */
    public List<BillPrintFieldRow> generateBill(String areaCode, int billCycle, String printedBy) {
        return generateBill(areaCode, billCycle, null, null, 1, printedBy);
    }

    /**
     * Same calculation, limited to one account, reusing its existing invoice number instead
     * of generating a new one from this run's position - used when regenerating a single
     * account's bill without reprocessing (and renumbering) the rest of the area. The caller
     * is responsible for reading the account's current invoice number (and current occurance,
     * already incremented by one for this call) out of the table before deleting its old rows,
     * and passing both back in here.
     */
    public List<BillPrintFieldRow> generateBillForAccount(String areaCode, int billCycle, String onlyAccNbr,
                                                           String invoiceNbr, int occurance, String printedBy) {
        return generateBill(areaCode, billCycle, onlyAccNbr, invoiceNbr, occurance, printedBy);
    }

    private List<BillPrintFieldRow> generateBill(String areaCode, int billCycle, String onlyAccNbr,
                                                  String invoiceNbrOverride, int occurance, String printedBy) {
        List<ReadingRow> allReadings = readingRepository.loadReadings(areaCode, billCycle);
        if (onlyAccNbr != null) {
            allReadings = allReadings.stream().filter(r -> onlyAccNbr.equals(r.getAccNbr())).toList();
        }
        if (allReadings.isEmpty()) {
            return List.of();
        }

        // Group readings by account, keeping the query's own order
        // (already sorted by red_code, dly_pack, wlk_ord).
        Map<String, List<ReadingRow>> readingsByAccount = new LinkedHashMap<>();
        for (ReadingRow r : allReadings) {
            readingsByAccount.computeIfAbsent(r.getAccNbr(), k -> new ArrayList<>()).add(r);
        }

        BillContext ctx = new BillContext();
        ctx.setAreaCode(areaCode);
        ctx.setBillCycle(billCycle);
        ctx.setCmdBillFormat(0);       // Max_Len=10 layout - see BtnOkClick, line 752-756
        ctx.setOptMethIntra(false);    // this API always runs the normal, non-interactive mode
        ctx.setPrnBillType("0");
        // Note: whether the old account number is shown is no longer a
        // fixed setting - it's decided per account, from real data
        // (see hasOldAccNbr in generatePage).

        // ----- NbrofSheetsPerArea (lines 1700-1743): build AccList + sheet counts -----
        int maxLen = ctx.getCmdBillFormat() == 0 ? 10 : 12;
        int constLines = 5;
        List<String> accList = new ArrayList<>(readingsByAccount.keySet());
        List<Integer> sheetsPerAcc = new ArrayList<>();
        for (String accNbr : accList) {
            ReadingRow first = readingsByAccount.get(accNbr).get(0);
            int byTxnHistory = referenceDataRepository.nbrofSheetsPerAcc(accNbr, maxLen, constLines, billCycle);
            int byMeterSets = referenceDataRepository.nbrofMtrSet(first.getInstId());
            sheetsPerAcc.add(Math.max(byTxnHistory, byMeterSets));
        }
        ctx.setAccList(accList);
        ctx.setSheetsPerAcc(sheetsPerAcc);

        // ----- IniPrintVal (lines 554-610): once-per-run setup -----
        ctx.setMaxTxnLines(ctx.getCmdBillFormat() == 0 ? 10 : 12);
        String billMonth = tariffRepository.getBillMonth(billCycle);
        ctx.setBillMonth(billMonth);
        ctx.setTrifDate(BillDateUtils.toTrifDate(billMonth));
        StopChqMessages messages = referenceDataRepository.getStopChqMsg(billCycle);
        ctx.setMessageLine1(messages.line1());
        ctx.setMessageLine2(messages.line2());
        ctx.setMessageLine3(messages.line3());
        ctx.setMessageLine4(messages.line4());
        Set<String> stopChqAccounts = referenceDataRepository.openStopChq(billCycle);

        // ----- the main loop: one account at a time, one page at a time -----
        List<BillPrintFieldRow> allRows = new ArrayList<>();
        for (int accIndex = 0; accIndex < accList.size(); accIndex++) {
            String accNbr = accList.get(accIndex);
            try {
                allRows.addAll(generateBillForOneAccount(ctx, areaCode, billCycle, invoiceNbrOverride,
                        readingsByAccount, sheetsPerAcc, accList, accIndex, accNbr, stopChqAccounts));
            } catch (Exception e) {
                // No per-account error handling existed before this - one bad account's exception
                // used to abort the whole area's run with zero indication of which account or why
                // (confirmed: this call has no try/catch anywhere else, and this app's own logs
                // don't reach the console or server.log in this WildFly deployment, so the UI only
                // ever showed a bare 500 with no detail at all). Wrapping with the account number
                // at least makes the real cause visible in the job's errorMessage.
                throw new IllegalStateException(
                        "Failed to generate bill for account " + accNbr + " (area " + areaCode
                                + ", cycle " + billCycle + "): " + e, e);
            }
        }

        // Print/regenerate audit - same value on every row of this run (madam's reprint-audit
        // request; see BillPrintFieldRow for why this is denormalized across every field row).
        LocalDate today = LocalDate.now();
        String nowTime = java.time.LocalTime.now().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss"));
        for (BillPrintFieldRow row : allRows) {
            row.setOccurance(occurance);
            row.setPrintUser(printedBy);
            row.setPrintDate(today);
            row.setPrintTime(nowTime);
        }

        return allRows;
    }

    private List<BillPrintFieldRow> generateBillForOneAccount(BillContext ctx, String areaCode, int billCycle,
            String invoiceNbrOverride, Map<String, List<ReadingRow>> readingsByAccount, List<Integer> sheetsPerAcc,
            List<String> accList, int accIndex, String accNbr, Set<String> stopChqAccounts) {
            List<BillPrintFieldRow> allRows = new ArrayList<>();
            List<ReadingRow> accountReadings = readingsByAccount.get(accNbr);
            int sheetsForThisAccount = sheetsPerAcc.get(accIndex);

            // Net metering can be registered (customer.net_type set, meter-2
            // readings already in rdngs) before its scheme has actually
            // started - confirmed from madam's corrected .NET code
            // (hasNetMeter). Until the start cycle (netmeter.added_blcy)
            // arrives, the account must be billed as an ordinary customer:
            // no net-metering labels, and the second meter's readings must
            // not create an extra export page.
            boolean netMeterActive = true;
            if (referenceDataRepository.hasNetMeterRecord(accNbr)) {
                Integer startCycle = referenceDataRepository.getNetMeterStartCycle(accNbr);
                netMeterActive = startCycle == null || startCycle <= billCycle;
            }

            // one meter-set's readings per page (mtr_seq = 1, 2, 3...)
            Map<Integer, List<ReadingRow>> byMtrSeq = new TreeMap<>();
            for (ReadingRow r : accountReadings) {
                if (!netMeterActive && r.getMtrSeq() != null && r.getMtrSeq() > 1) {
                    continue;
                }
                byMtrSeq.computeIfAbsent(r.getMtrSeq(), k -> new ArrayList<>()).add(r);
            }

            // per-account state, reset before the first page (IniPrintVal, lines 576-593)
            MonthlyTotals monTot = referenceDataRepository.openMonTot(accNbr, billCycle);
            applyMonthlyTotals(ctx, monTot);
            ctx.setNetMeterActive(netMeterActive);
            ctx.setOldAccNbr(referenceDataRepository.getOldAccNbr(accNbr));
            ctx.setMaxCrdtDate(referenceDataRepository.getMaxCrdtDate(billCycle, areaCode));
            List<TransactionRow> txns = transactionRepository.loadTransactionsAndPayments(
                    accNbr, billCycle, referenceDataRepository::seekDesc);
            ctx.setInvoiceNbr(invoiceNbrOverride != null ? invoiceNbrOverride
                    : generateInvoiceNbr(areaCode, billCycle, accIndex));
            ctx.setTxnCounter(0);
            ctx.setTxnDate("");

            int pageCounter = 1;
            for (Map.Entry<Integer, List<ReadingRow>> pageEntry : byMtrSeq.entrySet()) {
                ctx.setPageCounter(pageCounter);
                ctx.setMtrSeq(pageEntry.getKey());
                boolean isLastPageForAccount = pageCounter == sheetsForThisAccount;

                allRows.addAll(generatePage(ctx, accNbr, pageEntry.getValue(), txns,
                        isLastPageForAccount, stopChqAccounts.contains(accNbr)));

                pageCounter++;
            }

            // WritetoBillFormat (lines 592-593, 1636-1637): first/last audit record
            referenceDataRepository.writetoBillFormat(
                    accIndex == 0 ? "0" : "1", areaCode, billCycle, accNbr, ctx.getInvoiceNbr(),
                    accountReadings.get(0).getRedCode(), accountReadings.get(0).getDlyPack(),
                    "R", "AUTO", "", "A", String.valueOf(ctx.getCmdBillFormat()));

            return allRows;
    }

    private void applyMonthlyTotals(BillContext ctx, MonthlyTotals m) {
        ctx.setBfBal(m.bfBal());
        ctx.setFixedChg(m.fixedChg());
        ctx.setTotGst(m.totGst());
        ctx.setTotAmt(m.totAmt());
        ctx.setTotKwo(m.totKwo());
        ctx.setTotKwp(m.totKwp());
        ctx.setTotKwd(m.totKwd());
        ctx.setFac(m.fac());
    }

    /**
     * BillPrint.pas, GenInvoiceNbr (line 2117): areaCode + billCycle + a
     * 5-digit sequence number, one higher each time. Reproduced here as a
     * simple running counter per run, since this API generates a whole
     * area+cycle in one call rather than incrementing account by account
     * across separate requests, as the original interactive screen did.
     */
    private String generateInvoiceNbr(String areaCode, int billCycle, int sequenceFromZero) {
        int seq = sequenceFromZero + 1;
        return areaCode + billCycle + String.format("%05d", seq);
    }

    /**
     * BillPrint.pas, bill_pint_from_table (lines 622-1641) plus the extra
     * fields from fsHsb86.pas's override (lines 529-605). Builds every
     * printable field for ONE page of ONE account.
     */
    private List<BillPrintFieldRow> generatePage(BillContext ctx, String accNbr,
                                                  List<ReadingRow> pageReadings,
                                                  List<TransactionRow> txns,
                                                  boolean isLastPageForAccount,
                                                  boolean isStopChqFlagged) {
        List<BillPrintFieldRow> rows = new ArrayList<>();
        ReadingRow base = pageReadings.get(0); // customer-level fields are the same on every row here
        int billCycle = ctx.getBillCycle();
        int pageNo = ctx.getPageCounter();

        // ----- lines 695-727: header, tax invoice, area line -----
        TaxInvoiceResult taxInv = referenceDataRepository.getTaxInv(accNbr);
        if (taxInv.taxInvoice()) {
            add(rows, accNbr, billCycle, pageNo, "1.1", 280, 810, "Arial Black", "12", "Regular",
                    "C", "Tax Invoice", 0, null, null);
            add(rows, accNbr, billCycle, pageNo, "1.1", 370, 825, "Courier New", "10", "Regular",
                    "C", "VAT Reg. No. :" + taxInv.taxNumber(), 0, null, null);
        }
        String areaName = tariffRepository.setAreaName(ctx.getAreaCode());
        add(rows, accNbr, billCycle, pageNo, "1.2", 280, 790, "Courier New", "10", "Regular", "C",
                base.getRedCode() + "-" + base.getDlyPack() + "-" + base.getWlkOrd() + "        " + areaName,
                0, null, null);

        // ----- lines 743-760: name, address, invoice number -----
        add(rows, accNbr, billCycle, pageNo, "1.0", 45, 765, "Courier New", "10", "Regular", "C",
                base.getName(), 0, null, null);
        add(rows, accNbr, billCycle, pageNo, "1.0", 45, 755, "Courier New", "10", "Regular", "C",
                base.getAddressL1(), 0, null, null);
        add(rows, accNbr, billCycle, pageNo, "1.0", 45, 745, "Courier New", "10", "Regular", "C",
                base.getAddressL2() + " " + base.getCity(), 0, null, null);
        add(rows, accNbr, billCycle, pageNo, "1.3", 460, 740, "Courier New", "10", "Regular", "C",
                ctx.getInvoiceNbr(), 0, null, null);

        // ----- lines 762-769: bill month -----
        add(rows, accNbr, billCycle, pageNo, "2.0", 100, 710, "Courier New", "10", "Regular", "C",
                ctx.getBillMonth(), 0, null, null);

        // ----- lines 771-793: account number, old account number (only if one exists), security deposit -----
        // Rule: always show the current account number. Also show the old
        // one, but only for accounts that actually have one - decided from
        // the real data (getOldAccNbr), not a fixed setting.
        add(rows, accNbr, billCycle, pageNo, "2.1", 268, 715, "Arial Black", "9", "Regular", "C",
                accNbr, 0, null, null);
        // Security deposit position: moved from (465,700) to (525,705) -
        // confirmed against real printed bills (area48cycle455prt_bak) and now
        // independently confirmed by madam's corrected .NET code
        // (EmitHeader: AddFloat(..., "2.20", 525, 705, ..., tot_sec_dep)).
        add(rows, accNbr, billCycle, pageNo, "2.2", 525, 705, "Courier New", "10", "Regular", "F", "",
                0, base.getTotSecDep(), null);
        boolean hasOldAccNbr = ctx.getOldAccNbr() != null && !ctx.getOldAccNbr().isEmpty();
        if (hasOldAccNbr) {
            add(rows, accNbr, billCycle, pageNo, "2.1", 268, 705, "Courier New", "8", "Regular", "C",
                    "Old Ac/No - " + ctx.getOldAccNbr(), 0, null, null);
        }

        // ----- lines 805-819: credit date, tariff description, contracted demand -----
        add(rows, accNbr, billCycle, pageNo, "2.3", 125, 680, "Courier New", "8", "Regular", "D", "",
                0, null, ctx.getMaxCrdtDate());

        // Net metering (madam, 2026-11): customer.net_type picks which label
        // shows at (250,680) - the slot tariff description used to sit in.
        // Confirmed directly against real printed bills (area48cycle455prt_bak)
        // for net_type 1/2/3; net_type "0" (normal customers) and "4" (whose
        // own tariff description already reads "Net Plus Plus") get no extra
        // label here at all. isImportPage follows mtr_seq, since net metering
        // customers get one page for the import meter and one for the export
        // meter - confirmed the same way.
        String netType = base.getNetType();
        // Also requires ctx.isNetMeterActive() - a customer can have net_type
        // already set before their net metering scheme's start cycle has
        // actually arrived (confirmed from madam's corrected .NET code); see
        // where netMeterActive is computed in generateBill's per-account loop.
        boolean hasNetType = netType != null && !netType.isEmpty() && !"0".equals(netType)
                && ctx.isNetMeterActive();
        boolean isImportPage = ctx.getMtrSeq() == 1;
        // IMPORT/EXPORT prints on every account's meter page, not just net metering ones -
        // confirmed against a real standard-tariff bill (account 6670700067, no net type at all).
        add(rows, accNbr, billCycle, pageNo, "2.3", 300, 660, "Courier New", "8", "Regular", "C",
                isImportPage ? "IMPORT" : "EXPORT", 0, null, null);
        if (hasNetType) {
            String netLabel = switch (netType) {
                case "1" -> "Net Metering";
                case "2" -> "Net Accounting";
                case "3" -> "Net Plus";
                default -> null;
            };
            if (netLabel != null) {
                add(rows, accNbr, billCycle, pageNo, "2.3", 250, 680, "Courier New", "8", "Regular", "C",
                        netLabel, 0, null, null);
            }
            if (!isImportPage) {
                String cfLabel = switch (netType) {
                    case "1" -> "C/F Units";
                    case "2" -> "Net Export";
                    default -> null;
                };
                if (cfLabel != null) {
                    add(rows, accNbr, billCycle, pageNo, "2.3", 414, 628, "Courier New", "8", "Regular", "C",
                            cfLabel, 0, null, null);
                }
                if ("1".equals(netType)) {
                    // C/F Units numeric value: confirmed from madam's corrected
                    // .NET code - always a flat 0. This shares its pixel spot
                    // (425,589) with the KWD meter's normal rate cell below, so
                    // that cell is suppressed instead of being overwritten -
                    // see suppressExportMeterRate below.
                    add(rows, accNbr, billCycle, pageNo, "2.3", 425, 589, "Courier New", "10", "Regular", "F",
                            "", 0, BigDecimal.ZERO, null);
                }
            }
        }
        // Net Metering (net_type "1") export page only: the KWD meter's rate
        // and amount would otherwise land on the same pixel spot as the C/F
        // Units value just added above, and the KWP meter's rate/amount are
        // forced to 0 there too - confirmed from madam's corrected .NET code
        // (EmitMeterBlock's specialExport branch: RemoveRows for KWD's 425/465
        // at column 589, SetFloatRows 0 for KWP's 425/465 at column 606).
        boolean suppressExportMeterRate = hasNetType && "1".equals(netType) && !isImportPage;

        // Tariff description moves to (250,687) - confirmed against the real
        // table; (250,680) is now the net-type label's spot above.
        String tariffDesc = referenceDataRepository.findTariffDesc(base.getCstTrf());
        add(rows, accNbr, billCycle, pageNo, "2.3", 250, 687, "Courier New", "8", "Regular", "C",
                tariffDesc, 0, null, null);
        ctx.setLastTariff(base.getCstTrf());
        add(rows, accNbr, billCycle, pageNo, "2.3", 465, 680, "Courier New", "8", "Regular", "F", "",
                0, base.getCntrDmnd() == null ? null : BigDecimal.valueOf(base.getCntrDmnd()), null);

        // ----- lines 821-832: reading date, previous date -----
        add(rows, accNbr, billCycle, pageNo, "3.1", 130, 635, "Courier New", "8", "Regular", "D", "",
                0, null, base.getRdngDate());
        add(rows, accNbr, billCycle, pageNo, "3.1", 200, 635, "Courier New", "8", "Regular", "D", "",
                0, null, base.getPrvDate());
        // "B/F" label: only for Net Metering (net_type "1"), only on the export page -
        // confirmed against real printed bills; Net Accounting/Net Plus don't carry
        // units forward this way (they settle in money, not units).
        if (hasNetType && "1".equals(netType) && !isImportPage) {
            add(rows, accNbr, billCycle, pageNo, "3.1", 110, 642, "Courier New", "8", "Regular", "C",
                    "B/F", 0, null, null);
            // B/F numeric value: confirmed from madam's corrected .NET code -
            // always a flat 0 (AddInt(..., "3.30", 110, 589, 10, 0)). Stored
            // at the same logical (110,589) ebill-api's PdfBillService.writeInt
            // already has a dedicated override for, drawing it at (125,589).
            add(rows, accNbr, billCycle, pageNo, "3.3", 110, 589, "Courier New", "10", "Regular", "N",
                    "", 0, null, null);
        }

        // ----- lines 834-1063: KWP / KWD / KWO / KVA meter sections -----
        BigDecimal tmpKwoRateForGst = null;
        for (String mtrType : List.of("KWP", "KWD", "KWO", "KVA")) {
            Optional<ReadingRow> maybeMeter = pageReadings.stream()
                    .filter(r -> mtrType.equals(r.getMtrType())).findFirst();
            if (maybeMeter.isEmpty()) {
                continue;
            }
            ReadingRow meter = maybeMeter.get();
            String paragraph = switch (mtrType) {
                case "KWP", "KWD" -> "3.3";
                case "KWO" -> "3.4";
                default -> "3.5"; // KVA
            };
            int baseRow = switch (mtrType) {
                case "KWP" -> 613;
                case "KWD" -> 596;
                case "KWO" -> 579;
                default -> 562; // KVA
            };

            if (ctx.getCmdBillFormat() == 0) {
                String desc = referenceDataRepository.getMtrTypeDesc(mtrType, meter.getCusCat());
                add(rows, accNbr, billCycle, pageNo, paragraph, 45, baseRow, "Courier New", "8", "Regular",
                        "C", desc, 0, null, null);
            }
            add(rows, accNbr, billCycle, pageNo, paragraph, 45, baseRow - 7, "Courier New", "8", "Regular",
                    "C", meter.getMtrNbr(), 0, null, null);

            if (!"KVA".equals(mtrType)) {
                add(rows, accNbr, billCycle, pageNo, paragraph, 260, baseRow - 7, "Courier New", "10",
                        "Regular", "N", "", meter.getRdn(), null, null);
                add(rows, accNbr, billCycle, pageNo, paragraph, 270, baseRow - 7, "Courier New", "10",
                        "Regular", "N", "", meter.getPrvRdn(), null, null);
            }
            add(rows, accNbr, billCycle, pageNo, paragraph, 275, baseRow - 7, "Courier New", "10",
                    "Regular", "N", "", meter.getUnits(), null, null);
            add(rows, accNbr, billCycle, pageNo, paragraph, 345, baseRow - 7, "Courier New", "10",
                    "Regular", "F", "", 0,
                    meter.getMFactor() == null ? null : BigDecimal.valueOf(meter.getMFactor()), null);

            if ("B".equals(meter.getCusCat())) {
                BigDecimal rate = tariffRepository.getCurrTariffRate(
                        ctx.getTrifDate(), meter.getCusCat(), meter.getCstTrf(), meter.getMtrType());
                boolean suppressKwdHere = suppressExportMeterRate && "KWD".equals(mtrType);
                boolean zeroKwpHere = suppressExportMeterRate && "KWP".equals(mtrType);
                if (!suppressKwdHere) {
                    add(rows, accNbr, billCycle, pageNo, paragraph, 425, baseRow - 7, "Courier New", "10",
                            "Regular", "F", "", 0, zeroKwpHere ? BigDecimal.ZERO : rate, null);
                    add(rows, accNbr, billCycle, pageNo, paragraph, 465, baseRow - 7, "Courier New", "10",
                            "Regular", "F", "", 0,
                            zeroKwpHere ? BigDecimal.ZERO
                                    : (meter.getComputedChg() == null ? null : BigDecimal.valueOf(meter.getComputedChg())),
                            null);
                }
                switch (mtrType) {
                    case "KWP" -> ctx.setKwpRate(rate);
                    case "KWD" -> ctx.setKwdRate(rate);
                    case "KWO" -> {
                        ctx.setKwoRate(rate);
                        ctx.setTmpKwoRate(rate);
                    }
                    default -> { /* KVA has no dedicated rate field in the original */ }
                }
            }
        }

        // ----- lines 1144-1150: KVAH meter number only -----
        pageReadings.stream().filter(r -> "KVAH".equals(r.getMtrType())).findFirst()
                .ifPresent(meter -> add(rows, accNbr, billCycle, pageNo, "3.8", 45, 520, "Courier New",
                        "8", "Regular", "C", meter.getMtrNbr(), 0, null, null));

        // ----- lines 1152-1174: 3-month average consumption per meter type -----
        for (String mtrType : List.of("KWP", "KWD", "KWO", "KVA")) {
            BigDecimal avg3 = referenceDataRepository.genMtrAvgs(base.getInstId(), mtrType, ctx.getMtrSeq());
            add(rows, accNbr, billCycle, pageNo, "3.91", 200, 530 - (15 * indexOf(mtrType)), "Courier New",
                    "8", "Regular", "C", mtrType.toLowerCase() + " avg" + String.format("%8.2f", avg3), 0,
                    null, null);
        }

        // ----- lines 1066, 1080-1093: fixed charge + fuel adjustment charge (last page only,
        // except net metering/accounting import+export accounts - confirmed against real printed
        // bills that both pages show the real charges, never "Do not Write") -----
        BigDecimal fixedChg = tariffRepository.getFixedChg(ctx.getTrifDate(), base.getCusCat(), base.getCstTrf());
        ctx.setFixedChg(fixedChg);
        if (isLastPageForAccount || hasNetType) {
            if (ctx.getCmdBillFormat() == 0) {
                boolean noFixedCharge = List.of("RL0", "RL1", "DM1").contains(base.getCstTrf());
                if (noFixedCharge) {
                    add(rows, accNbr, billCycle, pageNo, "3.6", 1850, 1187, "Courier New", "10", "Regular",
                            "F", "", 0, BigDecimal.ZERO, null);
                } else {
                    add(rows, accNbr, billCycle, pageNo, "3.6", 532, 535, "Courier New", "10", "Regular",
                            "F", "", 0, fixedChg, null);
                }
                if ("B".equals(base.getCusCat())) {
                    boolean higherFuelGroup = List.of("GP0", "GP1", "GP2", "GP3", "GV1", "GV2", "GV3")
                            .contains(ctx.getLastTariff());
                    BigDecimal totCombined = ctx.getTotKwo().multiply(ctx.getKwoRate())
                            .add(ctx.getTotKwd().multiply(ctx.getKwdRate()))
                            .add(ctx.getTotKwp().multiply(ctx.getKwpRate()));
                    BigDecimal fuelPercent = higherFuelGroup ? new BigDecimal("0.25") : new BigDecimal("0.15");
                    BigDecimal fuelCharge = totCombined.multiply(fuelPercent).setScale(2, RoundingMode.HALF_UP);
                    if (referenceDataRepository.isFuelApplicable(accNbr)) {
                        fuelCharge = BigDecimal.ZERO;
                    }
                    ctx.setFuelCharge(fuelCharge);
                    add(rows, accNbr, billCycle, pageNo, "3.6", 532, 515, "Courier New", "10", "Regular",
                            "F", "", 0, fuelCharge, null);
                }
            } else {
                add(rows, accNbr, billCycle, pageNo, "3.6", 532, 535, "Courier New", "10", "Regular", "F",
                        "", 0, fixedChg, null);
            }
        } else {
            String msg = "Do not Write";
            if (ctx.getCmdBillFormat() == 0) {
                add(rows, accNbr, billCycle, pageNo, "3.7", 465, 540, "Courier New", "10", "Regular", "C", msg, 0, null, null);
                add(rows, accNbr, billCycle, pageNo, "3.7", 465, 520, "Courier New", "10", "Regular", "C", msg, 0, null, null);
                add(rows, accNbr, billCycle, pageNo, "3.7", 465, 500, "Courier New", "10", "Regular", "C", msg, 0, null, null);
                add(rows, accNbr, billCycle, pageNo, "3.7", 465, 480, "Courier New", "10", "Regular", "C", msg, 0, null, null);
            } else {
                add(rows, accNbr, billCycle, pageNo, "3.7", 1850, 1166, "Courier New", "10", "Regular", "C", msg, 0, null, null);
                add(rows, accNbr, billCycle, pageNo, "3.7", 1850, 1250, "Courier New", "10", "Regular", "C", msg, 0, null, null);
            }
        }

        // ----- lines 1177-1204: total this cycle, printed date, concession block -----
        add(rows, accNbr, billCycle, pageNo, "3.91", 532, 490, "Courier New", "10", "Regular", "F", "",
                0, ctx.getTotAmt(), null);
        // SSC Levy - same mon_tot.tot_gst value already shown elsewhere, just with its own label
        // here, repeated on every page. Shown for every account, not just net metering ones -
        // confirmed against a real standard-tariff bill (account 6670700067, no net type at all).
        add(rows, accNbr, billCycle, pageNo, "3.91", 400, 505, "Courier New", "8", "Regular", "C",
                "SSC Levy", 0, null, null);
        add(rows, accNbr, billCycle, pageNo, "3.91", 532, 505, "Courier New", "10", "Regular", "F", "",
                0, ctx.getTotGst(), null);
        if (hasNetType) {
            // Rebate label only - the amount and "Cr" still need madam's formula
            // (netmtcons.rbt_chg is never populated, confirmed against 199 real
            // accounts across two areas - not a data gap, a genuine open question).
            // Shown only on the import page, only for net_type 1/2 - Net Plus
            // prints a blank row here on real bills, so nothing is added for it.
            if (isImportPage) {
                String rebateLabel = switch (netType) {
                    case "1" -> "Net Metering Rebate";
                    case "2" -> "Net Accounting Rebate";
                    default -> null;
                };
                if (rebateLabel != null) {
                    add(rows, accNbr, billCycle, pageNo, "3.91", 400, 521, "Courier New", "8", "Regular", "C",
                            rebateLabel, 0, null, null);
                    // Rebate amount: confirmed from madam's corrected .NET code
                    // (BillPrintDataSetBuilder.NetRebate) - it is simply the
                    // import meter's own KWD (day) reading's computed_chg,
                    // reused as-is, not a separate calculation. "Cr" is
                    // always shown next to it, unconditionally.
                    BigDecimal rebateAmt = pageReadings.stream()
                            .filter(r -> "KWD".equals(r.getMtrType()))
                            .findFirst()
                            .map(ReadingRow::getComputedChg)
                            .filter(java.util.Objects::nonNull)
                            .map(BigDecimal::valueOf)
                            .orElse(BigDecimal.ZERO);
                    add(rows, accNbr, billCycle, pageNo, "3.91", 532, 521, "Courier New", "10", "Regular", "F", "",
                            0, rebateAmt, null);
                    add(rows, accNbr, billCycle, pageNo, "3.91", 540, 521, "Courier New", "8", "Regular", "C",
                            "Cr", 0, null, null);
                }
            }
        }
        add(rows, accNbr, billCycle, pageNo, "3.9", 42, 502, "Courier New", "8", "Regular", "C",
                "This Invoice Printed ", 0, null, null);
        add(rows, accNbr, billCycle, pageNo, "3.9", 100, 490, "Courier New", "8", "Regular", "C",
                "on  " + LocalDate.now().format(java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy")),
                0, null, null);
        if ("O".equals(base.getCusCat())) {
            int concessionBlk = referenceDataRepository.getConcessionBlk(accNbr);
            add(rows, accNbr, billCycle, pageNo, "3.92", 120, 1418, "Courier New", "8", "Regular", "C",
                    "Concession Block :" + concessionBlk, 0, null, null);
        }

        // ----- lines 1207-1217: bill-format-1 filler rows -----
        if (ctx.getCmdBillFormat() != 0) {
            add(rows, accNbr, billCycle, pageNo, "3.93", 1125, 1313, "Courier New", "8", "Regular", "C",
                    "XXXXXXXXXXXXXXXXXXXXXXXXXXXX", 0, null, null);
            add(rows, accNbr, billCycle, pageNo, "3.93", 1125, 1355, "Courier New", "8", "Regular", "C",
                    "XXXXXXXXXXXXX", 0, null, null);
        }

        // ----- lines 1219-1247: GST applicability + max credit date (again) -----
        boolean gstApplicable = "Y".equals(base.getGstApl());
        ctx.setGstApplicable(gstApplicable);
        add(rows, accNbr, billCycle, pageNo, "4.0", 356, 460, "Courier New", "8", "Regular", "D", "",
                0, null, ctx.getMaxCrdtDate());

        // ----- lines 1250-1263: fuel charge + fuel GST (Prn_BillType = '2' only - never in this API) -----
        // Prn_BillType is always "0" for this API (see generateBill), so this block from the
        // original never applies here and is intentionally not reproduced.

        // ----- lines 1267-1327: balance brought forward + running transaction total -----
        BigDecimal txnTot = ctx.getBfBal();
        LocalDate bfBalDate = referenceDataRepository.getBFBalDate(billCycle, ctx.getAreaCode());
        if (ctx.getMtrSeq() == 1) {
            add(rows, accNbr, billCycle, pageNo, "4.0", 50, 415, "Courier New", "8", "Regular", "D", "",
                    0, null, bfBalDate);
            add(rows, accNbr, billCycle, pageNo, "4.0", 115, 415, "Courier New", "8", "Regular", "C",
                    "Balance B/F", 0, null, null);
            add(rows, accNbr, billCycle, pageNo, "4.0", 532, 415, "Courier New", "8", "Regular", "F", "",
                    0, txnTot.abs(), null);
            if (ctx.getBfBal().signum() < 0) {
                add(rows, accNbr, billCycle, pageNo, "4.0", 532, 415, "Courier New", "8", "Regular", "C",
                        "Cr", 0, null, null);
            }
            ctx.setTxnCounter(ctx.getTxnCounter() + 1);
        }
        if (pageNo > 1 && isLastPageForAccount) {
            add(rows, accNbr, billCycle, pageNo, "4.0", 115, 415, "Courier New", "8", "Regular", "C",
                    "B/F from Previous Page", 0, null, null);
            add(rows, accNbr, billCycle, pageNo, "4.0", 532, 415, "Courier New", "8", "Regular",
                    txnTot.signum() < 0 ? "F" : "C", "", 0, txnTot.abs(), null);
            if (txnTot.signum() < 0) {
                add(rows, accNbr, billCycle, pageNo, "4.0", 532, 415, "Courier New", "8", "Regular", "C",
                        "Cr", 0, null, null);
            }
            ctx.setTxnCounter(ctx.getTxnCounter() + 1);
        }
        if (pageNo == 1 && hasNetType) {
            // Net metering: one "Charge for this month" line using mon_tot.tot_amt
            // directly, replacing both the "last month" charge line and the
            // VAT/tax-for-last-month line below - confirmed against real printed
            // bills (no "last month" wording appears anywhere for these accounts,
            // and the running total at col 400 only balances if txnTot starts
            // from tot_amt here, not tot_amt-tot_gst).
            if (ctx.getTxnCounter() < ctx.getMaxTxnLines()) {
                txnTot = ctx.getTotAmt();
            }
            add(rows, accNbr, billCycle, pageNo, "4.0", 115, 400, "Courier New", "8", "Regular", "C",
                    "Charge for this month", 0, null, null);
            add(rows, accNbr, billCycle, pageNo, "4.0", 357, 400, "Courier New", "8", "Regular", "F", "",
                    0, txnTot, null);
            txnTot = txnTot.add(ctx.getBfBal());
            add(rows, accNbr, billCycle, pageNo, "4.0", 532, 400, "Courier New", "8", "Regular", "F", "",
                    0, txnTot.abs(), null);
            if (txnTot.signum() < 0) {
                add(rows, accNbr, billCycle, pageNo, "4.0", 532, 400, "Courier New", "8", "Regular", "C",
                        "Cr", 0, null, null);
            }
            ctx.setTxnCounter(ctx.getTxnCounter() + 1);
        } else if (pageNo == 1) {
            if (ctx.getTxnCounter() < ctx.getMaxTxnLines()) {
                txnTot = ctx.getTotAmt().subtract(ctx.getTotGst());
            }
            add(rows, accNbr, billCycle, pageNo, "4.0", 115, 400, "Courier New", "8", "Regular", "C",
                    "Charge for last month", 0, null, null);
            add(rows, accNbr, billCycle, pageNo, "4.0", 328, 400, "Courier New", "8", "Regular", "F", "",
                    0, txnTot, null);
            txnTot = txnTot.add(ctx.getBfBal());
            add(rows, accNbr, billCycle, pageNo, "4.0", 532, 400, "Courier New", "8", "Regular", "F", "",
                    0, txnTot.abs(), null);
            if (txnTot.signum() < 0) {
                add(rows, accNbr, billCycle, pageNo, "4.0", 532, 400, "Courier New", "8", "Regular", "C",
                        "Cr", 0, null, null);
            }
            ctx.setTxnCounter(ctx.getTxnCounter() + 1);

            TaxInvoiceResult taxAgain = referenceDataRepository.getTaxInv(accNbr);
            add(rows, accNbr, billCycle, pageNo, "4.0", 115, 385, "Courier New", "8", "Regular", "C",
                    taxAgain.taxInvoice() ? "VAT for last month" : "Tax Charges for last month", 0, null, null);
            add(rows, accNbr, billCycle, pageNo, "4.0", 328, 385, "Courier New", "8", "Regular", "F", "",
                    0, ctx.getTotGst(), null);
            txnTot = txnTot.add(ctx.getTotGst());
            add(rows, accNbr, billCycle, pageNo, "4.0", 532, 385, "Courier New", "8", "Regular", "F", "",
                    0, txnTot.abs(), null);
            if (txnTot.signum() < 0) {
                add(rows, accNbr, billCycle, pageNo, "4.0", 532, 385, "Courier New", "8", "Regular", "C",
                        "Cr", 0, null, null);
            }
            ctx.setTxnCounter(ctx.getTxnCounter() + 1);
        }

        // ----- lines 1424-1476: transaction / payment history rows -----
        int pos = ctx.getTxnCounter() < ctx.getMaxTxnLines() ? 370 : 415;
        if (ctx.getTxnCounter() >= ctx.getMaxTxnLines()) {
            ctx.setTxnCounter(1);
        }
        int shown = 0;
        for (TransactionRow t : txns) {
            String dateKey = t.getTranDate() == null ? "" : t.getTranDate().toLocalDate().toString();
            if (ctx.getTxnCounter() == 1 || !dateKey.equals(ctx.getTxnDate())) {
                ctx.setTxnDate(dateKey);
                add(rows, accNbr, billCycle, pageNo, "4.0", 50, pos, "Courier New", "8", "Regular", "D",
                        "", 0, null, t.getTranDate() == null ? null : t.getTranDate().toLocalDate());
            }
            add(rows, accNbr, billCycle, pageNo, "4.0", 115, pos, "Courier New", "8", "Regular", "C",
                    t.getTranDesc(), 0, null, null);
            BigDecimal amt = BigDecimal.valueOf(t.getTranAmt());
            if ("1".equals(t.getStatus())) {
                add(rows, accNbr, billCycle, pageNo, "4.0", 328, pos, "Courier New", "8", "Regular", "F",
                        "", 0, amt, null);
            } else if ("-1".equals(t.getStatus())) {
                add(rows, accNbr, billCycle, pageNo, "4.0", 423, pos, "Courier New", "8", "Regular", "F",
                        "", 0, amt, null);
            }
            int sign = "-1".equals(t.getStatus()) ? -1 : 1;
            txnTot = txnTot.add(amt.multiply(BigDecimal.valueOf(sign)));
            add(rows, accNbr, billCycle, pageNo, "4.0", 532, pos, "Courier New", "8", "Regular", "F", "",
                    0, txnTot.abs(), null);
            if (txnTot.signum() < 0) {
                add(rows, accNbr, billCycle, pageNo, "4.0", 532, pos, "Courier New", "8", "Regular", "C",
                        "Cr", 0, null, null);
            }
            ctx.setTxnCounter(ctx.getTxnCounter() + 1);
            pos -= 15;
            shown++;
            if (ctx.getTxnCounter() == ctx.getMaxTxnLines() - 2) {
                break;
            }
        }

        // ----- lines 1479-1497: running total shown again -----
        add(rows, accNbr, billCycle, pageNo, "4.0", 532, 285, "Courier New", "8", "Regular", "F", "",
                0, txnTot.abs(), null);
        if (txnTot.signum() < 0) {
            add(rows, accNbr, billCycle, pageNo, "4.0", 532, 285, "Courier New", "8", "Regular", "C",
                    "Cr", 0, null, null);
        }

        // ----- lines 1503-1544: fuel adjustment lines (bill format 1) / continue-next-page notice -----
        if (isLastPageForAccount) {
            if (ctx.getCmdBillFormat() != 0) {
                add(rows, accNbr, billCycle, pageNo, "4.0", 425, pos + 42, "Courier New", "8", "Regular",
                        "C", "Fuel Adjustment Charge", 0, null, null);
                add(rows, accNbr, billCycle, pageNo, "4.0", 1125, pos + 42, "Courier New", "8", "Regular",
                        "C", "............", 0, null, null);
                add(rows, accNbr, billCycle, pageNo, "4.0", 425, pos + 84, "Courier New", "8", "Regular",
                        "C", "GST for Fuel Adj. Charge", 0, null, null);
                add(rows, accNbr, billCycle, pageNo, "4.0", 1125, pos + 84, "Courier New", "8", "Regular",
                        "C", "............", 0, null, null);
                add(rows, accNbr, billCycle, pageNo, "4.0", 425, pos + 84, "Courier New", "8", "Regular",
                        "C", "Charge for this month", 0, null, null);
                add(rows, accNbr, billCycle, pageNo, "4.0", 1125, pos + 84, "Courier New", "8", "Regular",
                        "C", "............", 0, null, null);
            }
        } else if (ctx.getTxnCounter() < ctx.getMaxTxnLines()) {
            add(rows, accNbr, billCycle, pageNo, "4.0", 380, pos - 10, "Courier New", "8", "Regular", "C",
                    "Continue to Next Page . . .", 0, null, null);
        }

        // ----- lines 1560-1580: stop-cheque warning messages -----
        if (isStopChqFlagged) {
            add(rows, accNbr, billCycle, pageNo, "5.0", 345, 150, "Comic Sans MS", "12", "Regular", "C",
                    ctx.getMessageLine1(), 0, null, null);
            add(rows, accNbr, billCycle, pageNo, "5.0", 345, 135, "Comic Sans MS", "12", "Regular", "C",
                    ctx.getMessageLine2(), 0, null, null);
            add(rows, accNbr, billCycle, pageNo, "5.0", 345, 120, "Comic Sans MS", "12", "Regular", "C",
                    ctx.getMessageLine3(), 0, null, null);
            add(rows, accNbr, billCycle, pageNo, "5.0", 345, 105, "Comic Sans MS", "12", "Regular", "C",
                    ctx.getMessageLine4(), 0, null, null);
        }

        // ----- fsHsb86.pas override (lines 529-605): extra name/address/invoice/old-account block -----
        add(rows, accNbr, billCycle, pageNo, "7.00", 175, 205, "Courier New", "10", "Regular", "C",
                base.getName(), 0, null, null);
        add(rows, accNbr, billCycle, pageNo, "7.00", 175, 195, "Courier New", "10", "Regular", "C",
                base.getAddressL1(), 0, null, null);
        add(rows, accNbr, billCycle, pageNo, "7.00", 450, 195, "Courier New", "10", "Regular", "C",
                ctx.getInvoiceNbr(), 0, null, null);
        add(rows, accNbr, billCycle, pageNo, "7.00", 175, 185, "Courier New", "10", "Regular", "C",
                base.getAddressL2() + " " + base.getCity(), 0, null, null);
        add(rows, accNbr, billCycle, pageNo, "7.00", 115, 180, "Courier New", "10", "Regular", "C",
                ctx.getBillMonth(), 0, null, null);
        // Same rule as above: always the current account number, plus the
        // old one only when this account actually has one.
        add(rows, accNbr, billCycle, pageNo, "7.00", 115, 150, "Arial Black", "9", "Regular", "C",
                accNbr, 0, null, null);
        if (hasOldAccNbr) {
            add(rows, accNbr, billCycle, pageNo, "7.00", 115, 140, "Arial Black", "8", "Regular", "C",
                    "Old Ac/No - " + ctx.getOldAccNbr(), 0, null, null);
        }

        return rows;
    }

    private int indexOf(String mtrType) {
        return List.of("KWP", "KWD", "KWO", "KVA").indexOf(mtrType);
    }

    /** The Java equivalent of one call to Insert_data_bill_prt (BillPrint.pas, line 2165). */
    private void add(List<BillPrintFieldRow> rows, String accNbr, int billCycle, int pageNo,
                      String paragraph, double rowOrder, double colOrder,
                      String fontType, String fontSize, String fontStyle,
                      String dataType, String charVal, int intVal, BigDecimal flotVal, LocalDate dateVal) {
        BillPrintFieldRow row = new BillPrintFieldRow();
        row.setAccNbr(accNbr);
        row.setReportType(reportType);
        row.setBillCycle(billCycle);
        row.setAttriName1("");
        row.setPageNo(pageNo);
        row.setParagraph(new BigDecimal(paragraph));
        row.setRowOrder(BigDecimal.valueOf(rowOrder));
        row.setColOrder(BigDecimal.valueOf(colOrder));
        row.setFontType(fontType);
        row.setFontSize(fontSize);
        row.setFontStyle(fontStyle);
        row.setDataType(dataType);
        row.setCharVal(charVal == null ? "" : charVal);
        row.setIntVal(intVal);
        row.setFlotVal(flotVal == null ? new BigDecimal("0.00") : flotVal.setScale(2, RoundingMode.HALF_UP));
        row.setDateVal(dateVal);
        rows.add(row);
    }
}
