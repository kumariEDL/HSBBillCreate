package com.hsb.createhsbbill.repository;

import com.hsb.createhsbbill.model.BillPrintFieldRow;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Reads and writes the "area(code)cycle(cycle)prt" table.
 *
 * IMPORTANT: this table's name is DIFFERENT on every request - it depends
 * on the area code and bill cycle (e.g. area55cycle454prt, area01cycle368prt).
 * A normal Spring Data JPA repository cannot be used here, because JPA
 * needs one FIXED table name, decided in advance. So this class builds the
 * table name itself and runs plain SQL through JdbcTemplate instead - this
 * is the standard, safe way to handle a table whose name changes at runtime.
 *
 * Equivalent of: TBillPrint.Insert_data_bill_prt (BillPrint.pas, line 2165).
 */
@Repository
public class BillPrintFieldRepository {

    /**
     * A table name can never be a "?" placeholder in SQL - the database
     * driver only lets you parameterise VALUES, not table or column names.
     * So the area code has to be joined into the SQL text directly, which
     * means it MUST be checked first, or a bad area code could be used to
     * run something other than a simple insert (SQL injection).
     * Only letters and digits are allowed, 1 to 10 characters.
     */
    private static final Pattern SAFE_AREA_CODE = Pattern.compile("^[A-Za-z0-9]{1,10}$");

    /**
     * The full table name is checked again here, right before it is used,
     * as a second safety net - independent of whichever caller built it.
     */
    private static final Pattern SAFE_TABLE_NAME = Pattern.compile("^area[A-Za-z0-9]{1,10}cycle\\d{1,10}prt2$");

    private final JdbcTemplate jdbcTemplate;

    public BillPrintFieldRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Builds the table name the same way BillPrint.pas does
     * (BillPrint.pas line 642 / 2174):
     *   'Area' + gAreaCode + 'cycle' + IntToStr(gBillCycle) + 'prt'
     * Informix is not case-sensitive about table names, and the real table
     * we tested against came back as all lower-case (area01cycle368prt),
     * so this always builds the name in lower case to match exactly.
     *
     * Deliberately writes to the "prt2" table, not the original "prt" table that the
     * old/existing production process still relies on - madam's explicit instruction, so
     * that if this new system has a bug, it cannot corrupt or affect the table the current
     * production process already depends on. The "prt" table is left completely untouched.
     */
    public String tableNameFor(String areaCode, int billCycle) {
        if (areaCode == null || !SAFE_AREA_CODE.matcher(areaCode).matches()) {
            throw new IllegalArgumentException("Invalid area code: " + areaCode);
        }
        if (billCycle < 0) {
            throw new IllegalArgumentException("Invalid bill cycle: " + billCycle);
        }
        return "area" + areaCode.toLowerCase() + "cycle" + billCycle + "prt2";
    }

    /** True if this area/cycle's table has already been created in the database. */
    public boolean tableExists(String tableName) {
        requireSafeTableName(tableName);
        Integer count = jdbcTemplate.queryForObject(
                "select count(*) from systables where tabname = ?", Integer.class, tableName);
        return count != null && count > 0;
    }

    /**
     * Creates the area/cycle table. Columns match exactly what insert() below
     * writes - and their types/sizes match the real, already-working tables
     * (confirmed directly against area55cycle455prt's actual column
     * definitions), NOT BillPrint.pas's own disabled create-table block
     * (lines 646-669), which turned out to use undersized decimal columns
     * (row_order/col_order need room for values like 1850, not just 999.99).
     */
    public void createTable(String tableName) {
        requireSafeTableName(tableName);
        String sql = "create table " + tableName + " ("
                + "acc_nbr varchar(10), report_type varchar(8), bill_cycle smallint, "
                + "attri_name1 varchar(30), page_no smallint, paragraph decimal(8,2), "
                + "row_order decimal(8,2), col_order decimal(8,2), font_type varchar(15), "
                + "font_size varchar(10), font_style varchar(15), data_type char(1), "
                + "char_val varchar(100), int_val integer, flot_val decimal(15,2), date_val date, "
                + "occurance integer, print_user varchar(50), print_date date, print_time varchar(8))";
        jdbcTemplate.execute(sql);
    }

    /**
     * One-time (but safe to re-run) schema fix for prt2 tables created before the print-audit
     * columns existed - ALTERs every already-existing area*cycle*prt2 table that is still
     * missing them. New tables already get the columns from createTable() above; this only
     * needs to run once per environment (e.g. once here, and once again against the real "59"
     * production server when this feature is rolled out there).
     */
    public MigrationResult migrateAuditColumns() {
        List<String> tableNames = jdbcTemplate.queryForList(
                "select tabname from systables where tabname matches 'area*cycle*prt2'", String.class);
        List<String> migrated = new java.util.ArrayList<>();
        List<String> alreadyOk = new java.util.ArrayList<>();
        for (String tableName : tableNames) {
            if (!SAFE_TABLE_NAME.matcher(tableName).matches()) {
                continue; // not actually one of ours - be conservative, skip it
            }
            Integer hasColumn = jdbcTemplate.queryForObject(
                    "select count(*) from syscolumns where tabid = "
                            + "(select tabid from systables where tabname = ?) and colname = 'occurance'",
                    Integer.class, tableName);
            if (hasColumn != null && hasColumn > 0) {
                alreadyOk.add(tableName);
                continue;
            }
            jdbcTemplate.execute("alter table " + tableName
                    + " add (occurance integer, print_user varchar(50), print_date date, print_time varchar(8))");
            migrated.add(tableName);
        }
        return new MigrationResult(migrated, alreadyOk);
    }

    public record MigrationResult(List<String> migrated, List<String> alreadyUpToDate) {
    }

    /** True if this area/cycle's table already has bill rows in it. */
    public boolean hasRows(String tableName) {
        requireSafeTableName(tableName);
        Integer count = jdbcTemplate.queryForObject("select count(*) from " + tableName, Integer.class);
        return count != null && count > 0;
    }

    /**
     * Clears every row out of this area/cycle's table, so it can be
     * recalculated and reinserted from scratch. Only ever called when the
     * caller explicitly asked to overwrite - never automatically.
     */
    public void deleteAllRows(String tableName) {
        requireSafeTableName(tableName);
        jdbcTemplate.update("delete from " + tableName);
    }

    /** True if this account currently has any rows in this area/cycle's table. */
    public boolean hasRowsForAccount(String tableName, String accNbr) {
        requireSafeTableName(tableName);
        Integer count = jdbcTemplate.queryForObject(
                "select count(*) from " + tableName + " where acc_nbr = ?", Integer.class, accNbr);
        return count != null && count > 0;
    }

    /**
     * The invoice number already stored for this account, or null if it has none yet - read
     * before deleting the account's old rows, so a single-account regenerate can reuse the
     * exact same number instead of generating a new one that could collide with another
     * account's existing invoice number (see "1.3", the field generateBill writes it under).
     */
    public String findInvoiceNbr(String tableName, String accNbr) {
        requireSafeTableName(tableName);
        List<String> values = jdbcTemplate.queryForList(
                "select char_val from " + tableName + " where acc_nbr = ? and attri_name1 = '1.3'",
                String.class, accNbr);
        return values.isEmpty() ? null : values.get(0);
    }

    /**
     * How many times this account's bill data has already been generated (1 the first time,
     * 2+ after single-account regenerates) - read before deleting its old rows, so a regenerate
     * can bump it by one instead of resetting it. 0 if the account has no rows yet, or its rows
     * predate this column (old prt2 table not yet migrated - see migrateAuditColumns()).
     */
    public int findOccurance(String tableName, String accNbr) {
        requireSafeTableName(tableName);
        List<Integer> values = jdbcTemplate.queryForList(
                "select occurance from " + tableName + " where acc_nbr = ?", Integer.class, accNbr);
        return values.isEmpty() || values.get(0) == null ? 0 : values.get(0);
    }

    /**
     * Clears just one account's rows out of this area/cycle's table, so it can be recalculated
     * and reinserted on its own, without touching any other account's bill. Only ever called
     * when the caller explicitly asked to regenerate that one account.
     */
    public void deleteRowsForAccount(String tableName, String accNbr) {
        requireSafeTableName(tableName);
        jdbcTemplate.update("delete from " + tableName + " where acc_nbr = ?", accNbr);
    }

    private void requireSafeTableName(String tableName) {
        if (tableName == null || !SAFE_TABLE_NAME.matcher(tableName).matches()) {
            throw new IllegalArgumentException("Invalid table name: " + tableName);
        }
    }

    /**
     * Inserts one row into the given area/cycle table - the Java equivalent
     * of one call to Insert_data_bill_prt.
     *
     * @param tableName the exact table name, e.g. "area01cycle368prt" -
     *                  normally produced by tableNameFor(...) above
     * @param row       the 16 values to insert
     */
    public void insert(String tableName, BillPrintFieldRow row) {
        if (tableName == null || !SAFE_TABLE_NAME.matcher(tableName).matches()) {
            throw new IllegalArgumentException("Invalid table name: " + tableName);
        }

        String sql = "insert into " + tableName + " ("
                + "acc_nbr, report_type, bill_cycle, attri_name1, page_no, paragraph, "
                + "row_order, col_order, font_type, font_size, font_style, data_type, "
                + "char_val, int_val, flot_val, date_val, "
                + "occurance, print_user, print_date, print_time"
                + ") values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

        jdbcTemplate.update(sql,
                row.getAccNbr(),
                row.getReportType(),
                row.getBillCycle(),
                row.getAttriName1(),
                row.getPageNo(),
                row.getParagraph(),
                row.getRowOrder(),
                row.getColOrder(),
                row.getFontType(),
                row.getFontSize(),
                row.getFontStyle(),
                row.getDataType(),
                row.getCharVal(),
                row.getIntVal(),
                row.getFlotVal(),
                row.getDateVal(),
                row.getOccurance(),
                row.getPrintUser(),
                row.getPrintDate(),
                row.getPrintTime());
    }
}
