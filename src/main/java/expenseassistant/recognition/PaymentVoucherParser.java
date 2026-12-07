package expenseassistant.recognition;

import java.awt.image.BufferedImage;
import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import expenseassistant.recognition.PageParser.Fields;

final class PaymentVoucherParser {
    private static final Pattern HOTEL = Pattern.compile("预订酒店|酒店旗舰店|酒店专营店|房型详情|评价酒店|酒店订单|酒店预订");
    private static final Pattern PAID = Pattern.compile("在线付|在线支付|实付|已付|已完成");
    private static final Pattern TRANSFER = Pattern.compile("支付成功|账单详情|转[账帐]单号|交易单号|转[账帐]成功");
    private static final Pattern ACCEPTED = Pattern.compile("已被接收|已接收|已收款");
    private static final Pattern OTHER_USE = Pattern.compile("餐饮|餐费|外卖|打车|的士|滴滴|出行|乘车|车费|代驾"
            + "|机票|航空|火车|铁路|高铁|通行费|高速|停车|加油");
    private static final Pattern CHANNEL_ORDER_PREFIX = Pattern.compile("(?:转[账帐]|交易|支付|渠道)$");
    private static final String AMOUNT = "([0-9]+(?:[.,][0-9]{1,2})?)(?![0-9.,])";
    private static final String GAP = "[\\s:：?？©()（）]*";
    private static final Pattern HOTEL_AMOUNT = Pattern.compile("(?:在\\h*线\\h*(?:支\\h*)?付|实\\h*付)(?:\\h*金额)?"
            + GAP + "(?:[¥￥]\\h*)?" + AMOUNT);
    private static final Pattern TRANSFER_AMOUNT = Pattern.compile("(?:[¥￥]\\s*"
            + "|(?:实付|支付金额|收款金额|转[账帐]金额|付款金额)" + GAP + "(?:[¥￥]\\h*)?)" + AMOUNT);
    private static final Pattern NIGHTS = Pattern.compile("(?<![0-9.,])([1-9][0-9]*)\\h*晚(?![餐饭点时])");
    private static final Pattern YEAR = Pattern.compile("(20[0-9]{2})\\h*年");
    private static final String MONTH_DAY = "[0-9]{1,2}\\h*[月./-]\\h*[0-9]{1,2}\\h*日?";
    private static final String STAY_DATE = "((?:20[0-9]{2}\\h*[年./-]\\h*)?" + MONTH_DAY + ")(?![0-9])";
    private static final Pattern CHECK_IN = stayLabel("入\\h*住");
    private static final Pattern CHECK_OUT = stayLabel("(?:离\\h*店|退\\h*房)");
    private static final Pattern WEEKDAY = Pattern.compile("(" + MONTH_DAY + ")\\h*(?:周|星期)\\h*([一二三四五六日天])");

    private PaymentVoucherParser() {}

    static boolean isPaymentVoucher(String text) {
        String compact = PageParser.compact(text);
        return isHotel(compact) || TRANSFER.matcher(compact).find()
                || (compact.contains("微信转账") || compact.contains("微信转帐")) && ACCEPTED.matcher(compact).find();
    }

    private static boolean isHotel(String text) {
        return HOTEL.matcher(text).find() && PAID.matcher(text).find();
    }

    static boolean hasNonHotelPurpose(String text) {
        return OTHER_USE.matcher(PageParser.compact(text)).find();
    }

    static void captureNonHotelPurpose(Fields fields) {
        if (hasNonHotelPurpose(fields.source.text())) {
            fields.rule("voucherPurpose", "OTHER", "正文含明确非住宿用途");
        }
    }

    static void extract(Fields fields, List<String> warnings) {
        boolean hotel = isHotel(PageParser.compact(fields.source.text()));
        captureOrder(fields);
        captureAmount(fields, warnings, hotel ? HOTEL_AMOUNT : TRANSFER_AMOUNT);
        if (hotel) {
            fields.rule("subtype", "HOTEL", "酒店已支付订单");
            fields.capture("nights", NIGHTS, 1, value -> value, "订单住宿晚数");
            captureStayDates(fields);
        } else {
            captureNonHotelPurpose(fields);
        }
    }

    static boolean reliable(PageResult page) {
        return page.faceMinor() != null;
    }

    private static void captureOrder(Fields fields) {
        String text = fields.source.text();
        var orders = PageParser.ORDER_ID.matcher(text);
        while (orders.find()) {
            int lineStart = text.lastIndexOf('\n', orders.start() - 1) + 1;
            String prefix = PageParser.compact(text.substring(lineStart, orders.start()));
            if (!CHANNEL_ORDER_PREFIX.matcher(prefix).find()) {
                fields.add("orderKey", orders, 1, value -> value.toUpperCase(Locale.ROOT), "明确标示的商户订单号");
            }
        }
    }

    private static void captureAmount(Fields fields, List<String> warnings, Pattern amountPattern) {
        var amounts = amountPattern.matcher(fields.source.text());
        var values = new ArrayList<String>();
        while (amounts.find()) {
            values.add(normalizedMoney(amounts.group(1)));
        }
        boolean conflict = values.stream().filter(java.util.Objects::nonNull).distinct().count() > 1;
        if (conflict) {
            warnings.add("AMOUNT_CONFLICT");
        }
        amounts.reset();
        while (amounts.find()) {
            fields.add("gross", amounts, 1, raw -> conflict ? null : normalizedMoney(raw), "付款凭证人民币金额");
        }
        if (!values.isEmpty()) {
            fields.rule("currency", "CNY", "付款凭证人民币金额");
        }
    }

    private static String normalizedMoney(String raw) {
        Long minor = PageParser.minor(raw);
        return minor == null ? null : BigDecimal.valueOf(minor, 2).toPlainString();
    }

    private static Pattern stayLabel(String label) {
        return Pattern.compile(label + "(?:\\h*(?:日期|时间))?\\h*[:：]?\\h*" + STAY_DATE
                + "(?!\\h*[:：][0-9])");
    }

    private static void captureStayDates(Fields fields) {
        var source = fields.source;
        Integer year = yearContext(source.text());
        DateEntry start = labelledDate(source.text(), CHECK_IN, year);
        DateEntry end = labelledDate(source.text(), CHECK_OUT, year);
        if (start == null && end == null) {
            captureStayRange(fields, year);
        } else if (start == null || end == null || !start.day().isAfter(end.day())) {
            addDate(fields, "startDate", start);
            addDate(fields, "endDate", end);
        }
    }

    private static Integer yearContext(String text) {
        var years = YEAR.matcher(text).results().map(match -> Integer.valueOf(match.group(1))).distinct().toList();
        return years.size() == 1 ? years.getFirst() : null;
    }

    private static DateEntry labelledDate(String text, Pattern label, Integer year) {
        var matcher = label.matcher(text);
        DateEntry date = null;
        while (matcher.find()) {
            DateEntry candidate = dateEntry(matcher, year);
            if (candidate != null) {
                if (date != null && !date.day().equals(candidate.day())) {
                    return null;
                }
                date = candidate;
            }
        }
        return date;
    }

    private static DateEntry dateEntry(Matcher matcher, Integer year) {
        String raw = PageParser.compact(matcher.group(1)).replace("日", "");
        String[] parts = raw.split("[年月./-]");
        try {
            LocalDate date;
            if (parts.length == 3) {
                date = LocalDate.of(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]), Integer.parseInt(parts[2]));
            } else if (parts.length == 2 && year != null) {
                date = LocalDate.of(year, Integer.parseInt(parts[0]), Integer.parseInt(parts[1]));
            } else {
                return null;
            }
            return new DateEntry(date, matcher.start(1), matcher.end(1));
        } catch (DateTimeException invalid) {
            return null;
        }
    }

    private static void captureStayRange(Fields fields, Integer year) {
        var source = fields.source;
        var nights = NIGHTS.matcher(source.text()).results().map(match -> match.group(1)).distinct().toList();
        if (year == null || nights.size() != 1 || nights.getFirst().length() > 4) {
            return;
        }
        // Hotel detail cards show both weekday-labelled dates in the row below the confirmed stay length.
        var length = NIGHTS.matcher(source.text());
        if (!length.find()) {
            return;
        }
        var dates = WEEKDAY.matcher(source.text());
        int startAt = length.end();
        if (!dates.find(startAt)) {
            return;
        }
        var start = weekdayDate(dates, year);
        var between = dates.end();
        if (!dates.find() || !source.text().substring(between, dates.start()).isBlank()) {
            return;
        }
        var end = weekdayDate(dates, year);
        if (start != null && end != null && alignedDates(source, start, end)
                && ChronoUnit.DAYS.between(start.day(), end.day()) == Integer.parseInt(nights.getFirst())) {
            addDate(fields, "startDate", start);
            addDate(fields, "endDate", end);
        }
    }

    private static DateEntry weekdayDate(Matcher match, Integer year) {
        DateEntry date = dateEntry(match, year);
        String[] names = {"一", "二", "三", "四", "五", "六", "日"};
        String weekday = "天".equals(match.group(2)) ? "日" : match.group(2);
        return date != null && weekday.equals(names[date.day().getDayOfWeek().getValue() - 1]) ? date : null;
    }

    private static boolean alignedDates(PageText source, DateEntry start, DateEntry end) {
        var left = source.bounds(start.start(), start.end());
        var right = source.bounds(end.start(), end.end());
        return left != null && right != null && right.x() > left.x() + left.width()
                && Math.abs(left.y() - right.y()) < Math.min(left.height(), right.height());
    }

    private static void addDate(Fields fields, String key, DateEntry entry) {
        if (entry != null) {
            fields.addAt(key, entry.start(), entry.end(), entry.day().toString(), "订单住宿起止日期");
        }
    }

    static BufferedImage contrastPaleTransfer(BufferedImage image) {
        int tint = 0;
        int sampled = 0;
        for (int y = 0; y < image.getHeight(); y += 8) {
            for (int x = 0; x < image.getWidth(); x += 8) {
                int rgb = image.getRGB(x, y);
                int red = rgb >>> 16 & 0xff;
                int green = rgb >>> 8 & 0xff;
                int blue = rgb & 0xff;
                if (red >= 230 && green >= 170 && blue >= 130 && red - green >= 14 && green - blue >= 12) {
                    tint++;
                }
                sampled++;
            }
        }
        if (tint * 20L < sampled) {
            return null;
        }
        var contrasted = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_BYTE_GRAY);
        var raster = contrasted.getRaster();
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                int blue = image.getRGB(x, y) & 0xff;
                raster.setSample(x, y, 0, Math.clamp((blue - 190) * 4, 0, 255));
            }
        }
        return contrasted;
    }

    private record DateEntry(LocalDate day, int start, int end) {}
}
