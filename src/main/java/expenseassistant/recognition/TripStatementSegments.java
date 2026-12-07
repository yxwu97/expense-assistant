package expenseassistant.recognition;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

import expenseassistant.recognition.PageResult.Bounds;
import expenseassistant.recognition.PageResult.TripSegment;

final class TripStatementSegments {
    private static final Pattern HEADER = Pattern.compile("(序\\h*号)\\h*(车\\h*型)\\h*(上\\h*车\\h*时\\h*间)"
            + "\\h*(城\\h*市)\\h*(起\\h*点)\\h*(终\\h*点)"
            + "\\h*(里\\h*程(?:\\h*[（(\\[]\\h*公\\h*里\\h*[）)\\]])?)"
            + "\\h*(金\\h*额(?:\\h*[（(\\[]\\h*元\\h*[）)\\]])?)(?:\\h*(备\\h*注))?");
    private static final Pattern FOOTER = Pattern.compile("页\\h*码\\h*[:：]");
    private static final Pattern DAY = Pattern.compile("^([0-9]{1,2})\\h*[-./]\\h*([0-9]{1,2})(?![0-9])");
    private static final Pattern PLACES = Pattern.compile("(?:市|县)\\h+(\\S+)\\h+(\\S+)\\h+[0-9]");

    private TripStatementSegments() {}

    static List<TripSegment> extract(PageText source, LocalDate rangeStart, LocalDate rangeEnd,
                                     Pattern singleLinePattern) {
        var header = header(source);
        return header == null ? singleLine(source, rangeStart, rangeEnd, singleLinePattern)
                : tableRows(cells(source, header), rangeStart, rangeEnd);
    }

    private static Header header(PageText source) {
        var match = HEADER.matcher(source.text());
        if (!match.find()) {
            return null;
        }
        var centers = new ArrayList<Double>();
        double space = 0;
        for (int column = 1; column <= match.groupCount(); column++) {
            if (match.start(column) < 0) {
                break;
            }
            Bounds bounds = source.bounds(match.start(column), match.end(column));
            if (bounds == null || bounds.width() <= 0
                    || !centers.isEmpty() && center(bounds) <= centers.getLast()) {
                return null;
            }
            centers.add(center(bounds));
            if (column == 1) {
                space = bounds.width() * 0.4;
            }
        }
        var after = source.text().indexOf('\n', match.end());
        var footer = FOOTER.matcher(source.text());
        int end = footer.find(match.end()) ? footer.start() : source.text().length();
        return new Header(after < 0 ? match.end() : after + 1, end, centers, space);
    }

    private static List<Cell> cells(PageText source, Header header) {
        var cells = new ArrayList<Cell>();
        PageText.Span first = null;
        PageText.Span previous = null;
        for (var span : source.spans()) {
            if (span.start() < header.start() || span.start() >= header.end()) {
                continue;
            }
            if (previous != null && startsCell(source, previous, span, header.space())) {
                cells.add(cell(source, header, first, previous));
                first = null;
            }
            if (first == null) {
                first = span;
            }
            previous = span;
        }
        if (first != null) {
            cells.add(cell(source, header, first, previous));
        }
        return cells;
    }

    private static boolean startsCell(PageText source, PageText.Span previous, PageText.Span next, double space) {
        return next.bounds().x() - previous.bounds().x() - previous.bounds().width() > space
                || source.text().substring(previous.end(), next.start()).contains("\n");
    }

    private static Cell cell(PageText source, Header header, PageText.Span first, PageText.Span last) {
        Bounds bounds = first.bounds().union(last.bounds());
        int closest = 0;
        for (int index = 1; index < header.centers().size(); index++) {
            if (Math.abs(header.centers().get(index) - center(bounds))
                    < Math.abs(header.centers().get(closest) - center(bounds))) {
                closest = index;
            }
        }
        return new Cell(closest, bounds.y() + bounds.height() / 2,
                source.text().substring(first.start(), last.end()).strip());
    }

    private static double center(Bounds bounds) {
        return bounds.x() + bounds.width() / 2;
    }

    private static List<TripSegment> tableRows(List<Cell> cells, LocalDate rangeStart, LocalDate rangeEnd) {
        var anchors = cells.stream().filter(cell -> cell.column() == 0 && cell.text().matches("[0-9]+"))
                .sorted(Comparator.comparingDouble(Cell::y)).toList();
        var segments = new ArrayList<TripSegment>();
        double top = 0;
        for (int index = 0; index < anchors.size(); index++) {
            double bottom = index == anchors.size() - 1 ? 1
                    : (anchors.get(index).y() + anchors.get(index + 1).y()) / 2;
            var row = new StringBuilder[8];
            for (Cell cell : cells) {
                if (cell.y() >= top && cell.y() < bottom && cell.column() < row.length) {
                    int column = cell.column();
                    if (row[column] == null) {
                        row[column] = new StringBuilder();
                    }
                    row[column].append(cell.text());
                }
            }
            var day = DAY.matcher(value(row, 2));
            LocalDate date = day.find() ? PageParser.segmentDate(rangeStart, rangeEnd, day.group(1), day.group(2)) : null;
            segments.add(new TripSegment(date, date, present(value(row, 4)), present(value(row, 5)),
                    PageParser.minor(value(row, 7)), PageParser.decimal(value(row, 6))));
            top = bottom;
        }
        return segments;
    }

    private static String value(StringBuilder[] row, int column) {
        return row[column] == null ? "" : row[column].toString();
    }

    private static String present(String text) {
        return text.isBlank() ? null : text;
    }

    private static List<TripSegment> singleLine(PageText source, LocalDate start, LocalDate end, Pattern pattern) {
        var result = new ArrayList<TripSegment>();
        var rows = pattern.matcher(source.text());
        while (rows.find()) {
            LocalDate day = PageParser.segmentDate(start, end, rows.group(2), rows.group(3));
            var places = PLACES.matcher(rows.group());
            boolean hasPlaces = places.find();
            result.add(new TripSegment(day, day, hasPlaces ? places.group(1) : null,
                    hasPlaces ? places.group(2) : null, PageParser.minor(rows.group(5)), PageParser.decimal(rows.group(4))));
        }
        return result;
    }

    static boolean reconciles(List<TripSegment> segments, Long totalMinor) {
        if (totalMinor == null || segments.isEmpty()) {
            return false;
        }
        long sum = 0;
        try {
            for (var segment : segments) {
                if (segment.minor() == null) {
                    return false;
                }
                sum = Math.addExact(sum, segment.minor());
            }
        } catch (ArithmeticException overflow) {
            return false;
        }
        return sum == totalMinor;
    }

    private record Header(int start, int end, List<Double> centers, double space) {}
    private record Cell(int column, double y, String text) {}
}
