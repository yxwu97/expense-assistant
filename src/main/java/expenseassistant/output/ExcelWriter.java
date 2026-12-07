package expenseassistant.output;

import expenseassistant.casework.CaseException;
import expenseassistant.intake.TypeInference.CaseType;
import expenseassistant.output.ExportSnapshot.ExpenseRow;
import expenseassistant.output.TemplateCatalog.Layout;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.PageMargin;
import org.apache.poi.ss.usermodel.SheetVisibility;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFFont;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.awt.Font;
import java.awt.font.FontRenderContext;
import java.awt.font.LineBreakMeasurer;
import java.awt.font.TextAttribute;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.text.AttributedString;
import java.text.BreakIterator;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class ExcelWriter {
    private static final String DATE_FORMAT = "yyyy-mm-dd";
    private static final String TRAVEL_DATE_FORMAT = "m\"月\"d\"日\"";
    private static final String AMOUNT_FORMAT = "0.00";
    private static final int PRIVATE_CAR_DATE_WIDTH = 14 * 256;
    private static final FontRenderContext FONT_CONTEXT = new FontRenderContext(null, true, true);
    private static final float EXCEL_ROW_LIMIT = 409;
    private final TemplateCatalog templates;

    public ExcelWriter(TemplateCatalog templates) {
        this.templates = templates;
    }

    public void write(ExportSnapshot snapshot, Path target) throws IOException {
        var template = templates.resolve(snapshot.templateHash(), snapshot.type());
        var specs = sheetSpecs(snapshot, template.layout());
        try (var stream = Files.newInputStream(template.file()); var book = new XSSFWorkbook(stream)) {
            var sheets = specs.stream().map(spec -> TemplateCatalog.verifyTemplate(book, spec.layout())).toList();
            retainSheets(book, sheets);
            for (int index = 0; index < sheets.size(); index++) {
                writeSheet(book, sheets.get(index), specs.get(index), snapshot.reimburser());
            }
            book.getCreationHelper().createFormulaEvaluator().evaluateAll();
            book.setForceFormulaRecalculation(false);
            try (var output = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW)) {
                book.write(output);
            }
        }
    }

    private List<SheetSpec> sheetSpecs(ExportSnapshot snapshot, Layout mainLayout) {
        var main = new SheetSpec(snapshot.type(), mainLayout, snapshot.rows());
        if (snapshot.type() != CaseType.TRAVEL || snapshot.taxiRows().isEmpty()) return List.of(main);
        var taxi = templates.resolve(snapshot.templateHash(), CaseType.TAXI);
        return List.of(main, new SheetSpec(CaseType.TAXI, taxi.layout(), snapshot.taxiRows()));
    }

    private void writeSheet(XSSFWorkbook book, XSSFSheet sheet, SheetSpec spec, String reimburser) {
        var layout = spec.layout();
        if (spec.type() == CaseType.PRIVATE_CAR) {
            sheet.setColumnWidth(0, Math.max(sheet.getColumnWidth(0), PRIVATE_CAR_DATE_WIDTH));
        }
        int extra = spec.extra();
        if (sheet.getLastRowNum() + (long) extra >= 1_048_576) {
            throw new CaseException("LAYOUT_OVERFLOW", "报销行数超过 Excel 上限");
        }
        expandRows(sheet, layout, extra);
        int total = spec.totalRow();
        var styles = new CellStyles(book);
        measureHeadings(sheet, layout, styles, layout.firstRow() - 2);
        var widths = textWidths(sheet, layout, layout.firstRow() - 1);
        for (int row = layout.firstRow(); row < total; row++) {
            writeDetail(spec.type(), sheet, layout, styles, row, spec.values(row), widths);
        }
        writeTotals(sheet, layout, styles, total);
        writeReimburser(sheet, layout, styles, extra, reimburser);
        paginate(book, sheet, layout, total, extra);
    }

    public void evaluateAndVerify(ExportSnapshot snapshot, Path output) throws IOException {
        var source = templates.resolve(snapshot.templateHash(), snapshot.type());
        var specs = sheetSpecs(snapshot, source.layout());
        try (var originalStream = Files.newInputStream(source.file());
             var original = new XSSFWorkbook(originalStream);
             var stream = Files.newInputStream(output);
             var book = new XSSFWorkbook(stream)) {
            require(book.getNumberOfSheets() == specs.size() && book.getActiveSheetIndex() == 0
                    && book.getFirstVisibleTab() == 0, "成品工作表不符");
            for (int index = 0; index < specs.size(); index++) {
                var spec = specs.get(index);
                require(book.getSheetVisibility(index) == SheetVisibility.VISIBLE
                        && spec.layout().sheetName().equals(book.getSheetName(index))
                        && book.getSheetAt(index).isSelected() == (index == 0), "成品工作表不符");
                verifySheet(book, index, TemplateCatalog.verifyTemplate(original, spec.layout()), spec,
                        snapshot.reimburser());
            }
            if (specs.size() > 1) {
                verifyTaxiTotals(book, specs.getFirst(), specs.getLast());
            }
        }
    }

    private static void verifySheet(XSSFWorkbook book, int sheetIndex, XSSFSheet sourceSheet, SheetSpec spec,
                                    String reimburser) throws IOException {
        var sheet = book.getSheetAt(sheetIndex);
        var layout = spec.layout();
        int extra = spec.extra();
        require(sheet.getPrintSetup().getPaperSize() == sourceSheet.getPrintSetup().getPaperSize()
                && sheet.getPrintSetup().getLandscape() == layout.landscape(), "成品纸型或方向不符");
        var printArea = book.getPrintArea(sheetIndex);
        require(printArea != null && printArea.endsWith("!$A$1:$" + column(layout.columns() - 1)
                + "$" + (layout.printLastRow() + extra)), "成品打印范围不符");
        require(regions(sheet.getMergedRegions()).equals(regions(expandedMerges(sourceSheet.getMergedRegions(), layout, extra))),
                "合并区域与模板不符");
        if (sourceSheet.getCTWorksheet().isSetAutoFilter()) {
            int firstHeading = layout.firstRow() - 1;
            int lastDetail = spec.totalRow() - 1;
            require(sheet.getCTWorksheet().isSetAutoFilter()
                    && ("A" + firstHeading + ":" + column(layout.columns() - 1) + lastDetail)
                    .equals(sheet.getCTWorksheet().getAutoFilter().getRef()), "筛选范围不符");
        }
        verifySignatures(sourceSheet, sheet, layout, extra, reimburser);
        verifyAmounts(sheet, spec);
    }

    private static void verifyAmounts(XSSFSheet sheet, SheetSpec spec) throws IOException {
        var layout = spec.layout();
        int totalRow = spec.totalRow();
        var totals = new HashMap<Integer, BigDecimal>();
        for (int row = layout.firstRow(); row < totalRow; row++) {
            var values = spec.values(row);
            require(sheet.getRow(row - 1) != null, "成品缺少第 " + row + " 行");
            BigDecimal rowTotal = null;
            for (int col : writeColumns(spec.type(), layout)) {
                if (layout.hasRowTotal() && col == layout.totalColumn()) continue;
                XSSFCell cell = sheet.getRow(row - 1).getCell(col);
                Object expected = values.get(col);
                require(matches(cell, expected), "单元格与草稿不符 " + column(col) + row);
                if (spec.type() == CaseType.TRAVEL && col == 0 && expected instanceof LocalDate) {
                    require(TRAVEL_DATE_FORMAT.equals(cell.getCellStyle().getDataFormatString()), "差旅日期格式不符 A" + row);
                }
                if (expected instanceof BigDecimal amount && (layout.moneyColumns().containsKey(col)
                        || col == layout.quantityTotalColumn())) {
                    totals.merge(col, amount, BigDecimal::add);
                    if (layout.moneyColumns().containsKey(col)) {
                        rowTotal = rowTotal == null ? amount : rowTotal.add(amount);
                    }
                }
            }
            if (layout.hasRowTotal()) {
                verifyFormula(sheet, row, layout.totalColumn(), rowTotal, rowFormula(layout, row));
                if (rowTotal != null) totals.merge(layout.totalColumn(), rowTotal, BigDecimal::add);
            }
        }
        for (int col : sumColumns(layout)) {
            verifyFormula(sheet, totalRow, col, totals.get(col), totalFormula(layout, totalRow, col));
        }
    }

    private static void verifyTaxiTotals(XSSFWorkbook book, SheetSpec main, SheetSpec taxi) throws IOException {
        var mainTotal = book.getSheetAt(0).getRow(main.totalRow() - 1).getCell(6);
        var taxiTotal = book.getSheetAt(1).getRow(taxi.totalRow() - 1).getCell(taxi.layout().totalColumn());
        require(mainTotal.getCachedFormulaResultType() == taxiTotal.getCachedFormulaResultType(),
                "差旅主表与的士附表合计状态不符");
        if (mainTotal.getCachedFormulaResultType() == CellType.NUMERIC) {
            // Excel formula caches are floating point. Compare the payable amounts at cent precision.
            var mainAmount = BigDecimal.valueOf(mainTotal.getNumericCellValue()).setScale(2, RoundingMode.HALF_UP);
            var taxiAmount = BigDecimal.valueOf(taxiTotal.getNumericCellValue()).setScale(2, RoundingMode.HALF_UP);
            require(mainAmount.equals(taxiAmount), "差旅主表与的士附表合计金额不符");
        }
    }

    private static void retainSheets(XSSFWorkbook book, List<XSSFSheet> sheets) {
        for (int index = book.getNumberOfSheets() - 1; index >= 0; index--) {
            if (!sheets.contains(book.getSheetAt(index))) {
                book.removeSheetAt(index);
            }
        }
        for (int index = 0; index < sheets.size(); index++) {
            var sheet = sheets.get(index);
            if (book.getSheetIndex(sheet) != index) book.setSheetOrder(sheet.getSheetName(), index);
            book.setSheetVisibility(index, SheetVisibility.VISIBLE);
            sheet.setSelected(index == 0);
        }
        book.setActiveSheet(0);
        book.setSelectedTab(0);
        book.setFirstVisibleTab(0);
    }

    private record SheetSpec(CaseType type, Layout layout, List<ExpenseRow> rows) {
        int extra() { return Math.max(0, rows.size() - layout.capacity()); }
        int totalRow() { return layout.totalRow() + extra(); }

        Map<Integer, Object> values(int row) {
            int index = row - layout.firstRow();
            return index < rows.size() ? project(type, rows.get(index), layout) : Map.of();
        }
    }

    void expandRows(XSSFSheet sheet, Layout layout, int extra) {
        if (extra == 0) {
            return;
        }
        int pivot = layout.totalRow() - 1;
        var detail = sheet.getRow(pivot - 1);
        var merges = expandedMerges(sheet.getMergedRegions(), layout, extra);
        sheet.removeMergedRegions(java.util.stream.IntStream.range(0, sheet.getNumMergedRegions()).boxed().toList());
        sheet.shiftRows(pivot, sheet.getLastRowNum(), extra, true, false);
        for (int index = pivot; index < pivot + extra; index++) {
            var inserted = sheet.createRow(index);
            inserted.setHeight(detail.getHeight());
            if (detail.getRowStyle() != null) {
                inserted.setRowStyle(detail.getRowStyle());
            }
            for (var cell : detail) {
                inserted.createCell(cell.getColumnIndex(), CellType.BLANK).setCellStyle(cell.getCellStyle());
            }
        }
        merges.forEach(sheet::addMergedRegion);
    }

    private static List<CellRangeAddress> expandedMerges(List<CellRangeAddress> original, Layout layout, int extra) {
        int pivot = layout.totalRow() - 1;
        var result = new ArrayList<CellRangeAddress>();
        for (var merge : original) {
            if (merge.getFirstRow() >= pivot) {
                result.add(shift(merge, extra));
            } else {
                result.add(merge.copy());
                if (merge.getFirstRow() == pivot - 1 && merge.getLastRow() == pivot - 1) {
                    for (int count = 1; count <= extra; count++) {
                        result.add(shift(merge, count));
                    }
                }
            }
        }
        return result;
    }

    private static CellRangeAddress shift(CellRangeAddress range, int rows) {
        return new CellRangeAddress(range.getFirstRow() + rows, range.getLastRow() + rows,
                range.getFirstColumn(), range.getLastColumn());
    }

    private static List<String> regions(List<CellRangeAddress> ranges) {
        return ranges.stream().map(CellRangeAddress::formatAsString).sorted().toList();
    }

    private static Map<Integer, Object> project(CaseType type, ExpenseRow row, Layout layout) {
        var fields = row.fields();
        var values = new LinkedHashMap<Integer, Object>();
        if (row.startDate() != null) {
            values.put(0, type == CaseType.TRAVEL || row.endDate() == null || row.endDate().equals(row.startDate())
                    ? row.startDate() : row.startDate() + "\n" + row.endDate());
        }
        switch (type) {
            case TRAVEL -> {
                text(values, 1, route(fields));
                text(values, 2, fields.get("vehicle"));
                quantity(values, 4, fields.get("nights"));
            }
            case ENTERTAINMENT -> {
                text(values, 1, fields.get("customer"));
                text(values, 2, fields.get("agenda"));
                text(values, 3, fields.get("detail"));
                text(values, 5, fields.get("note"));
            }
            case PRIVATE_CAR -> {
                text(values, 1, row.description());
                text(values, 2, fields.get("origin"));
                text(values, 3, fields.get("destination"));
                quantity(values, 4, fields.get("distanceKm"));
            }
            case TAXI -> {
                text(values, 2, route(fields));
                quantity(values, 3, fields.get("people"));
                text(values, 8, join(row.description(), fields.get("note"), "\n"));
            }
            case OTHER -> {
                text(values, 1, fields.get("location"));
                text(values, 2, fields.getOrDefault("detail", row.description()));
                text(values, 4, fields.get("note"));
            }
        }
        layout.moneyColumns().forEach((column, component) -> {
            Long minor = row.amounts().get(component);
            if (minor != null) {
                values.put(column, BigDecimal.valueOf(minor, 2));
            }
        });
        return values;
    }

    private static String route(Map<String, String> fields) {
        return fields.getOrDefault("route", join(fields.get("origin"), fields.get("destination"), " → "));
    }

    private static String join(String first, String second, String delimiter) {
        if (first == null || first.isBlank()) {
            return second;
        }
        return second == null || second.isBlank() ? first : first + delimiter + second;
    }

    private static void text(Map<Integer, Object> values, int column, String value) {
        if (value != null && !value.isEmpty()) {
            values.put(column, value);
        }
    }

    private static void quantity(Map<Integer, Object> values, int column, String value) {
        if (value != null && !value.isBlank()) {
            values.put(column, new BigDecimal(value));
        }
    }

    private static int[] writeColumns(CaseType type, Layout layout) {
        return type == CaseType.TAXI ? new int[]{0, 2, 3, 5, 8} : java.util.stream.IntStream.range(0, layout.columns()).toArray();
    }

    private static void writeDetail(CaseType type, XSSFSheet sheet, Layout layout, CellStyles styles,
                                    int rowNumber, Map<Integer, Object> values, float[] widths) {
        var row = sheet.getRow(rowNumber - 1);
        float height = row.getHeightInPoints();
        for (int col : writeColumns(type, layout)) {
            XSSFCell cell = row.getCell(col, org.apache.poi.ss.usermodel.Row.MissingCellPolicy.CREATE_NULL_AS_BLANK);
            boolean money = layout.moneyColumns().containsKey(col);
            Object value = values.get(col);
            if (layout.hasRowTotal() && col == layout.totalColumn()) {
                cell.setCellStyle(styles.forCell(cell, AMOUNT_FORMAT, false));
                replaceFormula(cell, rowFormula(layout, rowNumber));
            } else if (value instanceof String text) {
                if (text.length() > 32_767) {
                    throw overflow(sheet, rowNumber, col);
                }
                cell.setCellStyle(styles.forCell(cell, null, true));
                float demanded = requiredHeight(cell, text, widths[col], true);
                if (demanded > EXCEL_ROW_LIMIT) {
                    throw overflow(sheet, rowNumber, col);
                }
                height = Math.max(height, demanded);
                cell.setCellValue(text);
            } else if (value instanceof LocalDate date) {
                cell.setCellStyle(styles.forCell(cell, type == CaseType.TRAVEL ? TRAVEL_DATE_FORMAT : DATE_FORMAT, false));
                cell.setCellValue(date);
            } else {
                if (money) {
                    cell.setCellStyle(styles.forCell(cell, AMOUNT_FORMAT, false));
                }
                if (value instanceof BigDecimal decimal) {
                    double numeric = decimal.doubleValue();
                    if (!Double.isFinite(numeric) || decimal.stripTrailingZeros().precision() > 15
                            || BigDecimal.valueOf(numeric).compareTo(decimal) != 0) {
                        throw new CaseException("LAYOUT_OVERFLOW", "数值超出 Excel 可保留的精度 " + column(col) + rowNumber);
                    }
                    cell.setCellValue(numeric);
                } else {
                    cell.setBlank();
                }
            }
        }
        row.setHeightInPoints(height);
    }

    private static void measureHeadings(XSSFSheet sheet, Layout layout, CellStyles styles, int index) {
        var header = sheet.getRow(index);
        var widths = textWidths(sheet, layout, index);
        float height = header.getHeightInPoints();
        float filterButton = sheet.getCTWorksheet().isSetAutoFilter() ? 8 : 0;
        for (int col = 0; col < layout.columns(); col++) {
            String text = layout.headings().get(col);
            if (!text.isEmpty()) {
                XSSFCell cell = header.getCell(col);
                if (!cell.getCellStyle().getWrapText()) {
                    cell.setCellStyle(styles.forCell(cell, null, true));
                }
                // Reserve space for a filter button and WPS's header line padding.
                height = Math.max(height, requiredHeight(cell, text, widths[col] - filterButton, false) + 8);
            }
        }
        header.setHeightInPoints(height);
    }

    private static float[] textWidths(XSSFSheet sheet, Layout layout, int row) {
        float[] widths = new float[layout.columns()];
        for (int col = 0; col < widths.length; col++) {
            widths[col] = sheet.getColumnWidthInPixels(col) * 0.75f;
        }
        for (var merge : sheet.getMergedRegions()) {
            if (merge.getFirstRow() == row && merge.getLastRow() == row) {
                int anchor = merge.getFirstColumn();
                for (int col = anchor + 1; col <= merge.getLastColumn(); col++) {
                    widths[anchor] += widths[col];
                }
            }
        }
        return widths;
    }

    private static float requiredHeight(XSSFCell cell, String text, float width, boolean detail) {
        var font = font(cell.getCellStyle().getFont(), text);
        float em = font.getSize2D();
        float available = width - 5 - cell.getCellStyle().getIndention() * em;
        float lineHeight = font.getLineMetrics("国Ag01", FONT_CONTEXT).getHeight();
        var fullWidth = fullWidthFont(font, em);
        float height = 0;
        for (String line : text.split("\\R", -1)) {
            if (line.isEmpty()) {
                height += lineHeight;
                continue;
            }
            boolean cjkDetail = detail && line.codePoints().anyMatch(ExcelWriter::eastAsian);
            var lineFont = cjkDetail ? fullWidth : font;
            // WPS uses a larger text box for CJK glyphs than the Java font's ascent/descent sum.
            float advance = cjkDetail ? Math.max(lineHeight, em * 1.7f) : lineHeight;
            float lineWidth = Math.max(1, cjkDetail ? available - em * 0.5f : available);
            var attributed = new AttributedString(line);
            attributed.addAttribute(TextAttribute.FONT, lineFont);
            var wrap = new LineBreakMeasurer(attributed.getIterator(), BreakIterator.getLineInstance(Locale.CHINA), FONT_CONTEXT);
            while (wrap.getPosition() < line.length()) {
                wrap.nextLayout(lineWidth);
                height += advance;
            }
        }
        return (float) Math.ceil(height + (detail ? 6 : 4));
    }

    private static Font fullWidthFont(Font font, float em) {
        double width = font.getStringBounds("国", FONT_CONTEXT).getWidth();
        return width > 0 && width < em
                ? font.deriveFont(java.awt.geom.AffineTransform.getScaleInstance(em / width, 1)) : font;
    }

    private static boolean eastAsian(int codePoint) {
        return switch (Character.UnicodeScript.of(codePoint)) {
            case HAN, HANGUL, HIRAGANA, KATAKANA, BOPOMOFO -> true;
            default -> false;
        };
    }

    private static Font font(XSSFFont spreadsheetFont, String text) {
        int style = (spreadsheetFont.getBold() ? Font.BOLD : Font.PLAIN)
                | (spreadsheetFont.getItalic() ? Font.ITALIC : Font.PLAIN);
        int points = Math.max(1, spreadsheetFont.getFontHeightInPoints());
        var font = new Font(spreadsheetFont.getFontName(), style, points);
        if (font.canDisplayUpTo(text.replace("\n", "")) < 0) {
            return font;
        }
        for (String candidate : List.of("SimSun", "Songti SC", Font.SERIF)) {
            var alternative = new Font(candidate, style, points);
            if (alternative.canDisplayUpTo(text.replace("\n", "")) < 0) {
                return alternative;
            }
        }
        return font;
    }

    private static CaseException overflow(XSSFSheet sheet, int row, int column) {
        return new CaseException("LAYOUT_OVERFLOW", sheet.getSheetName() + "!" + column(column) + row + " 的内容超过可打印行高");
    }

    private static void writeTotals(XSSFSheet sheet, Layout layout, CellStyles styles, int rowNumber) {
        for (int col : sumColumns(layout)) {
            var cell = sheet.getRow(rowNumber - 1).getCell(col,
                    org.apache.poi.ss.usermodel.Row.MissingCellPolicy.CREATE_NULL_AS_BLANK);
            if (col != layout.quantityTotalColumn()) {
                cell.setCellStyle(styles.forCell(cell, AMOUNT_FORMAT, false));
            }
            replaceFormula(cell, totalFormula(layout, rowNumber, col));
        }
    }

    private static void replaceFormula(XSSFCell cell, String formula) {
        // Clear the template's shared formula before writing the formula for the final row position.
        if (cell.getCellType() == CellType.FORMULA) cell.removeFormula();
        cell.setCellFormula(formula);
    }

    private static void writeReimburser(XSSFSheet sheet, Layout layout, CellStyles styles, int extra, String name) {
        if (name == null) {
            return;
        }
        int rowNumber = layout.signatureRow() + extra;
        int col = layout.reimburserNameColumn();
        var row = sheet.getRow(rowNumber - 1);
        var label = row.getCell(layout.reimburserLabelColumn());
        var cell = row.getCell(col);
        if (cell == null) {
            cell = row.createCell(col);
            var rowStyle = row.getRowStyle();
            cell.setCellStyle(rowStyle == null ? label.getCellStyle() : rowStyle);
        }
        String text = layout.sharesReimburserCell() ? label.getStringCellValue() + name : name;
        cell.setCellStyle(styles.forCell(cell, null, true));
        float demanded = requiredHeight(cell, text, textWidths(sheet, layout, rowNumber - 1)[col], true);
        if (demanded > EXCEL_ROW_LIMIT) {
            throw overflow(sheet, rowNumber, col);
        }
        row.setHeightInPoints(Math.max(row.getHeightInPoints(), demanded));
        cell.setCellValue(text);
    }

    private static void verifySignatures(XSSFSheet source, XSSFSheet sheet, Layout layout, int extra,
                                         String name) throws IOException {
        int rowNumber = layout.signatureRow() + extra;
        var original = source.getRow(layout.signatureRow() - 1);
        var written = sheet.getRow(rowNumber - 1);
        require(written != null, "成品缺少签字行 " + rowNumber);
        for (var cell : original) {
            if (cell.getCellType() == CellType.STRING) {
                int col = cell.getColumnIndex();
                String expected = cell.getStringCellValue();
                if (name != null && layout.sharesReimburserCell() && col == layout.reimburserLabelColumn()) {
                    expected += name;
                }
                require(matches(written.getCell(col), expected), "成品签字区域不符 " + column(col) + rowNumber);
            }
        }
        if (!layout.sharesReimburserCell()) {
            int col = layout.reimburserNameColumn();
            require(matches(written.getCell(col), name), "成品报销人签字格不符 " + column(col) + rowNumber);
        }
    }

    private static List<Integer> sumColumns(Layout layout) {
        var columns = new java.util.TreeSet<>(layout.moneyColumns().keySet());
        columns.add(layout.totalColumn());
        if (layout.quantityTotalColumn() >= 0) {
            columns.add(layout.quantityTotalColumn());
        }
        return List.copyOf(columns);
    }

    private static String rowFormula(Layout layout, int row) {
        String range = layout.columns() == 11 ? "D" + row + ",F" + row + ":J" + row : "F" + row + ":H" + row;
        return blankOrSum(range);
    }

    private static String totalFormula(Layout layout, int total, int column) {
        String letter = column(column);
        return blankOrSum(letter + layout.firstRow() + ":" + letter + (total - 1));
    }

    private static String blankOrSum(String range) {
        return "IF(COUNT(" + range + ")=0,\"\",SUM(" + range + "))";
    }

    private static String column(int col) {
        return CellReference.convertNumToColString(col);
    }

    private static boolean matches(XSSFCell cell, Object value) {
        if (value == null) {
            return cell == null || cell.getCellType() == CellType.BLANK;
        }
        if (cell == null) {
            return false;
        }
        return switch (value) {
            case BigDecimal amount -> cell.getCellType() == CellType.NUMERIC
                    && amount.compareTo(BigDecimal.valueOf(cell.getNumericCellValue())) == 0;
            case LocalDate date -> cell.getCellType() == CellType.NUMERIC
                    && date.equals(cell.getLocalDateTimeCellValue().toLocalDate());
            case String text -> cell.getCellType() == CellType.STRING && text.equals(cell.getStringCellValue());
            default -> false;
        };
    }

    private static void verifyFormula(XSSFSheet sheet, int row, int col, BigDecimal expected, String formula) throws IOException {
        var cell = sheet.getRow(row - 1).getCell(col);
        var cellName = column(col) + row;
        require(cell != null && cell.getCellType() == CellType.FORMULA && cell.getCellFormula().equals(formula),
                "合计公式不符 " + cellName);
        if (expected == null) {
            require(cell.getCachedFormulaResultType() == CellType.STRING && cell.getStringCellValue().isEmpty(),
                    "合计缓存应为空 " + cellName);
            return;
        }
        require(cell.getCachedFormulaResultType() == CellType.NUMERIC, "合计缓存缺失 " + cellName);
        var value = BigDecimal.valueOf(cell.getNumericCellValue());
        require(value.setScale(Math.max(2, expected.scale()), RoundingMode.HALF_UP).compareTo(expected) == 0,
                "合计缓存金额不符 " + cellName);
    }

    private static void paginate(XSSFWorkbook book, XSSFSheet sheet, Layout layout, int total, int extra) {
        int printLastRow = layout.printLastRow() + extra;
        book.setPrintArea(book.getSheetIndex(sheet), 0, layout.columns() - 1, 0, printLastRow - 1);
        if (sheet.getCTWorksheet().isSetAutoFilter()) {
            sheet.setAutoFilter(new CellRangeAddress(layout.firstRow() - 2, total - 2, 0, layout.columns() - 1));
        }
        for (int rowBreak : sheet.getRowBreaks()) {
            sheet.removeRowBreak(rowBreak);
        }
        sheet.setRepeatingRows(new CellRangeAddress(0, layout.firstRow() - 2, -1, -1));
        var setup = sheet.getPrintSetup();
        setup.setFitWidth((short) 1);
        setup.setFitHeight((short) 0);
        sheet.setAutobreaks(true);
        float contentWidth = 0;
        for (int col = 0; col < layout.columns(); col++) {
            contentWidth += sheet.getColumnWidthInPixels(col) * 0.75f;
        }
        double widthPoints = paper(layout.landscape() ? 297 : 210) - 72
                * (sheet.getMargin(PageMargin.LEFT) + sheet.getMargin(PageMargin.RIGHT));
        double heightPoints = paper(layout.landscape() ? 210 : 297) - 72
                * (sheet.getMargin(PageMargin.TOP) + sheet.getMargin(PageMargin.BOTTOM));
        int scale = Math.min(100, (int) Math.floor(100 * (widthPoints - 4) / contentWidth));
        float remaining = (float) (heightPoints * 100 / scale - 4) - height(sheet, 1, layout.firstRow() - 1);
        float pageBody = remaining;
        float footer = height(sheet, total, printLastRow);
        boolean pageHasDetail = false;
        boolean breaks = false;
        for (int row = layout.firstRow(); row < total; row++) {
            float detail = sheet.getRow(row - 1).getHeightInPoints() + (row == total - 1 ? footer : 0);
            if (detail > pageBody) {
                throw new CaseException("LAYOUT_OVERFLOW", sheet.getSheetName() + " 第 " + row + " 行及签字区超出可打印高度");
            }
            if (detail > remaining && pageHasDetail) {
                sheet.setRowBreak(row - 2);
                remaining = pageBody;
                breaks = true;
            }
            pageHasDetail = true;
            remaining -= detail;
        }
        // Explicit breaks keep the final detail with its signature block on multi-page sheets.
        sheet.setFitToPage(!breaks);
        if (breaks) {
            setup.setScale((short) scale);
        }
    }

    private static float height(XSSFSheet sheet, int first, int last) {
        float result = 0;
        for (int row = first; row <= last; row++) {
            result += sheet.getRow(row - 1).getHeightInPoints();
        }
        return result;
    }

    private static double paper(int mm) {
        return mm * 72 / 25.4;
    }

    private static void require(boolean condition, String issue) throws IOException {
        if (!condition) {
            throw new IOException(issue);
        }
    }

    private record StyleKey(short original, String format, boolean wrap) {}

    private static final class CellStyles {
        private final XSSFWorkbook book;
        private final Map<StyleKey, XSSFCellStyle> variations = new HashMap<>();

        CellStyles(XSSFWorkbook book) {
            this.book = book;
        }

        XSSFCellStyle forCell(XSSFCell cell, String format, boolean wrap) {
            XSSFCellStyle original = cell.getCellStyle();
            return variations.computeIfAbsent(new StyleKey(original.getIndex(), format, wrap), key -> {
                var style = book.createCellStyle();
                style.cloneStyleFrom(original);
                if (key.format() != null) {
                    style.setDataFormat(book.createDataFormat().getFormat(key.format()));
                }
                if (key.wrap()) {
                    style.setWrapText(true);
                    style.setShrinkToFit(false);
                }
                return style;
            });
        }
    }
}
