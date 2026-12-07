package expenseassistant.matching;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.text.Normalizer;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import expenseassistant.intake.ScanService;
import expenseassistant.intake.ScanService.Format;
import expenseassistant.matching.ExpenseAmounts.Amount;
import expenseassistant.matching.ExpenseAmounts.Component;
import expenseassistant.matching.ExpenseMatcher.Evidence;
import expenseassistant.matching.ExpenseMatcher.Item;
import expenseassistant.matching.ExpenseMatcher.Link;
import expenseassistant.matching.ExpenseMatcher.Role;
import expenseassistant.recognition.PageParser;
import expenseassistant.recognition.PageResult;
import expenseassistant.recognition.PageResult.Kind;

public final class HotelPaymentVouchers {
    private static final String BASIS = "住宿付款凭证";
    private static final Pattern NAMED_VOUCHER = Pattern.compile(
            "(?:住宿|酒店|房费)?(?:付款|支付|转账)(?:凭证|截图|记录|回单)?[0-9_-]*");
    private static final Pattern HOTEL_NAME = Pattern.compile("住宿|酒店|房费");
    private static final Pattern NAMED_AMOUNT = Pattern.compile("(?<![0-9.])([0-9]+(?:\\.[0-9]{1,2})?)\\h*元");

    private HotelPaymentVouchers() {}

    static void match(String caseId, List<Evidence> sorted, List<Item> items, List<Link> links,
                      Set<String> used, Set<String> duplicates) {
        var vouchers = vouchers(sorted, used, duplicates);
        if (vouchers.isEmpty()) return;

        var byUnit = sorted.stream().collect(Collectors.toMap(Evidence::unitId, value -> value));
        var byItem = links.stream().collect(Collectors.groupingBy(Link::itemId));
        var stays = items.stream().filter(item -> "HOTEL".equals(item.subtype()))
                .map(item -> new Stay(item.id(), byItem.getOrDefault(item.id(), List.of()).stream()
                        .map(link -> byUnit.get(link.unitId())).filter(HotelPaymentVouchers::isHotelInvoice).toList()))
                .filter(stay -> !stay.invoices().isEmpty()).toList();
        if (stays.isEmpty()) {
            addPendingStays(caseId, vouchers, items, links);
        } else {
            linkVouchers(vouchers, stays, items, links);
        }
        items.replaceAll(item -> "HOTEL".equals(item.subtype()) ? supplementHotelFields(item, links, byUnit) : item);
    }

    private static void linkVouchers(List<Voucher> vouchers, List<Stay> stays, List<Item> items, List<Link> links) {
        boolean otherPendingItem = stays.size() == 1 && items.stream()
                .filter(item -> !stays.getFirst().itemId().equals(item.id()))
                .anyMatch(HotelPaymentVouchers::pending);
        for (Voucher voucher : vouchers) {
            var stay = findStay(voucher, stays, otherPendingItem);
            if (stay != null) links.add(support(stay.itemId(), voucher));
        }
    }

    private static List<Voucher> vouchers(List<Evidence> sorted, Set<String> used, Set<String> duplicates) {
        Set<String> hashes = new HashSet<>();
        List<Voucher> vouchers = new ArrayList<>();
        for (Evidence source : sorted) {
            if (used.contains(source.unitId()) || duplicates.contains(source.unitId())) continue;
            var voucher = candidate(source);
            if (voucher == null) continue;
            if (!hashes.add(source.sha256())) {
                duplicates.add(source.unitId());
            } else {
                vouchers.add(voucher);
            }
        }
        return vouchers;
    }

    private static Voucher candidate(Evidence source) {
        boolean named = namedVoucher(source);
        var kind = source.page().kind();
        if (kind != Kind.PAYMENT_VOUCHER && !(kind == Kind.UNKNOWN && named)) return null;

        boolean hotel = "HOTEL".equals(source.subtype());
        var name = name(source);
        if (!hotel && (PageParser.hasNonHotelPaymentPurpose(name)
                || source.pages().stream().anyMatch(page -> "OTHER".equals(page.value("voucherPurpose"))))) {
            return null;
        }
        return new Voucher(source, named, hotel || HOTEL_NAME.matcher(name).find());
    }

    private static boolean namedVoucher(Evidence source) {
        var format = ScanService.formatOf(Path.of(source.relativePath()));
        return (format == Format.PNG || format == Format.JPEG) && NAMED_VOUCHER.matcher(name(source)).matches();
    }

    private static String name(Evidence source) {
        return Normalizer.normalize(ExpenseMatcher.basename(source.relativePath()), Normalizer.Form.NFKC);
    }

    private static boolean pending(Item item) {
        return item.amounts().values().stream().noneMatch(amount -> amount.confirmedMinor() != null)
                || item.reviewReasons().stream().anyMatch(reason -> !"BUSINESS_DATE_MISSING".equals(reason));
    }

    private static Stay findStay(Voucher voucher, List<Stay> stays, boolean otherPendingItem) {
        var eligible = stays.stream().filter(stay ->
                stay.invoices().stream().allMatch(invoice -> compatible(voucher.source(), invoice))).toList();
        var order = voucher.source().orderKey();
        if (order != null) {
            var selected = uniqueStay(eligible, invoice -> order.equals(invoice.orderKey()));
            if (selected != null) return selected;
        }
        Long minor = cnyMinor(voucher.source());
        if (voucher.hotelEvidenced()) {
            var selected = uniqueStay(eligible, invoice -> sameDate(voucher.source(), invoice)
                    || minor != null && minor.equals(cnyMinor(invoice)));
            if (selected != null) return selected;
        }
        if (stays.size() != 1 || eligible.isEmpty()) return null;
        var only = eligible.getFirst();
        boolean matches = minor != null
                ? only.invoices().stream().anyMatch(invoice -> matchesAmount(minor, invoice))
                : voucher.hotelEvidenced() || voucher.named() && !otherPendingItem;
        return matches ? only : null;
    }

    private static Stay uniqueStay(List<Stay> stays, Predicate<Evidence> matches) {
        var matched = stays.stream().filter(stay -> stay.invoices().stream().anyMatch(matches)).limit(2).toList();
        return matched.size() == 1 ? matched.getFirst() : null;
    }

    private static boolean compatible(Evidence voucher, Evidence invoice) {
        return compatible(voucher.orderKey(), invoice.orderKey())
                && compatible(voucher.page().value("startDate"), invoice.page().value("startDate"))
                && compatible(voucher.page().value("endDate"), invoice.page().value("endDate"))
                && orderedDates(voucher.page().date("startDate"), invoice.page().date("endDate"))
                && orderedDates(invoice.page().date("startDate"), voucher.page().date("endDate"));
    }

    private static boolean compatible(String left, String right) {
        return left == null || right == null || left.equals(right);
    }

    private static boolean orderedDates(LocalDate start, LocalDate end) {
        return start == null || end == null || !end.isBefore(start);
    }

    private static boolean sameDate(Evidence voucher, Evidence invoice) {
        return List.of("startDate", "endDate").stream().anyMatch(key ->
                invoice.page().value(key) != null && invoice.page().value(key).equals(voucher.page().value(key)));
    }

    private static Long cnyMinor(Evidence source) {
        return "CNY".equals(source.page().value("currency")) ? source.chargeMinor() : null;
    }

    private static boolean matchesAmount(long paid, Evidence invoice) {
        Long billed = cnyMinor(invoice);
        return billed != null && billed >= 0 && paid >= billed && paid - billed <= 100
                || Objects.equals(paid, filenameMinor(invoice));
    }

    private static Long filenameMinor(Evidence invoice) {
        var amounts = NAMED_AMOUNT.matcher(name(invoice));
        var values = amounts.results().map(match -> match.group(1)).distinct().limit(2).toList();
        if (values.size() != 1) return null;
        try {
            return new BigDecimal(values.getFirst()).movePointRight(2).longValueExact();
        } catch (ArithmeticException invalid) {
            return null;
        }
    }

    private static void addPendingStays(String caseId, List<Voucher> vouchers, List<Item> items, List<Link> links) {
        var groups = vouchers.stream().collect(Collectors.groupingBy(voucher -> pendingStayId(caseId, voucher.source()),
                LinkedHashMap::new, Collectors.toList()));
        groups.forEach((itemId, group) -> {
            if (group.stream().noneMatch(Voucher::hotelEvidenced)) return;
            var minors = group.stream().map(voucher -> cnyMinor(voucher.source()))
                    .filter(Objects::nonNull).distinct().limit(2).toList();
            String face = minors.size() == 1 ? BigDecimal.valueOf(minors.getFirst(), 2).toPlainString() : null;
            var amount = new Amount(face, face != null ? "CNY" : null, null, BASIS + "金额待核对");
            String order = group.getFirst().source().orderKey();
            items.add(new Item(itemId, "HOTEL", null, null, "住宿", 0,
                    order == null ? Map.of() : Map.of("orderKey", order), Map.of(Component.HOTEL, amount),
                    List.of("AMOUNT_NEEDS_REVIEW", "BUSINESS_DATE_MISSING")));
            group.forEach(voucher -> links.add(support(itemId, voucher)));
        });
    }

    public static String pendingStayId(String caseId, Evidence voucher) {
        String key = Objects.requireNonNullElse(voucher.orderKey(), voucher.unitId());
        return ExpenseMatcher.stableId(caseId, "payment-voucher:" + key);
    }

    private static Link support(String itemId, Voucher voucher) {
        return new Link(itemId, voucher.source().unitId(), Role.SUPPORT, BASIS);
    }

    public static boolean isHotelInvoice(Evidence source) {
        return source != null && source.page().kind() == Kind.INVOICE && "HOTEL".equals(source.subtype());
    }

    public static Item supplementHotelFields(Item item, List<Link> effectiveLinks, Map<String, Evidence> byUnit) {
        var invoices = new ArrayList<PageResult>();
        var vouchers = new ArrayList<PageResult>();
        for (Link link : effectiveLinks) {
            if (!item.id().equals(link.itemId())) continue;
            var source = byUnit.get(link.unitId());
            if (source == null) continue;
            if (isHotelInvoice(source)) {
                invoices.addAll(source.pages());
            } else if (link.role() == Role.SUPPORT && "HOTEL".equals(source.subtype())
                    && source.page().kind() == Kind.PAYMENT_VOUCHER) {
                vouchers.addAll(source.pages());
            }
        }
        var start = field("startDate", invoices, vouchers);
        var end = field("endDate", invoices, vouchers);
        LocalDate startDate = start.date();
        LocalDate endDate = end.date();
        if (!orderedDates(startDate, endDate)) {
            if (start.supplemented()) startDate = null;
            if (end.supplemented()) endDate = null;
        }
        var nights = field("nights", invoices, vouchers).value();
        var fields = new LinkedHashMap<>(item.fields());
        if (nights == null) fields.remove("nights");
        else fields.put("nights", nights);
        var reasons = new ArrayList<>(item.reviewReasons());
        reasons.remove("BUSINESS_DATE_MISSING");
        if (startDate == null) reasons.add("BUSINESS_DATE_MISSING");
        return new Item(item.id(), item.subtype(), startDate, endDate, item.description(), item.stableOrder(),
                fields, item.amounts(), reasons);
    }

    private static HotelField field(String key, List<PageResult> invoices, List<PageResult> vouchers) {
        var invoiceValues = values(key, invoices);
        if (!invoiceValues.isEmpty()) {
            return new HotelField(invoiceValues.size() == 1 ? invoiceValues.getFirst() : null, false);
        }
        var voucherValues = values(key, vouchers);
        return new HotelField(voucherValues.size() == 1 ? voucherValues.getFirst() : null, true);
    }

    private static List<String> values(String key, List<PageResult> pages) {
        return pages.stream().flatMap(page -> page.fields().stream()).filter(field -> key.equals(field.key()))
                .map(PageResult.FieldCandidate::normalized).filter(Objects::nonNull).distinct().limit(2).toList();
    }

    private record Voucher(Evidence source, boolean named, boolean hotelEvidenced) {}
    private record Stay(String itemId, List<Evidence> invoices) {}
    private record HotelField(String value, boolean supplemented) {
        LocalDate date() { return value == null ? null : LocalDate.parse(value); }
    }
}
