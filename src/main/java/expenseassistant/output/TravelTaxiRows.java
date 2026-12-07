package expenseassistant.output;

import expenseassistant.draft.CaseView;
import expenseassistant.intake.TypeInference.CaseType;
import expenseassistant.matching.ExpenseAmounts.Component;
import expenseassistant.matching.ExpenseMatcher.Evidence;
import expenseassistant.matching.ExpenseMatcher.Item;
import expenseassistant.matching.ExpenseMatcher.Link;
import expenseassistant.matching.ExpenseMatcher.Role;
import expenseassistant.output.ExportSnapshot.ExpenseRow;
import expenseassistant.recognition.PageResult.Kind;
import expenseassistant.recognition.PageResult.TripSegment;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

import static java.util.stream.Collectors.groupingBy;
import static java.util.stream.Collectors.mapping;
import static java.util.stream.Collectors.toMap;
import static java.util.stream.Collectors.toSet;

public final class TravelTaxiRows {
    private static final Set<String> TAXI_SUBTYPES = Set.of("RIDE", "DRIVER");
    // Keep verified versions explicit. Earlier parsers could reconcile amounts while losing wrapped route text.
    private static final Set<String> TRIP_PARSER_VERSIONS = Set.of("6");
    private static final String TAXI = Component.TAXI.name();

    private TravelTaxiRows() {}

    public static List<ExpenseRow> project(CaseView view) {
        if (view.info().type() != CaseType.TRAVEL) return List.of();

        var tripUnits = view.sources().stream().filter(source -> !source.missing() && source.error() == null)
                .flatMap(source -> source.units().stream())
                .filter(unit -> unit.page().kind() == Kind.TRIP_STATEMENT)
                .collect(toMap(Evidence::unitId, Function.identity()));
        var tripLinks = view.links().stream()
                .filter(link -> link.role() == Role.SUPPORT && tripUnits.containsKey(link.unitId()))
                .collect(groupingBy(Link::itemId, mapping(Link::unitId, toSet())));
        var manualRoutes = view.overrides().stream().filter(value -> "route".equals(value.fieldKey()))
                .map(CaseView.OverrideView::targetId).collect(toSet());
        var result = new ArrayList<ExpenseRow>();
        for (var item : view.items()) {
            Long minor = confirmedTaxiMinor(item);
            if (minor == null && (!TAXI_SUBTYPES.contains(item.subtype()) || view.isAmountCleared(item.id(), Component.TAXI))) {
                continue;
            }
            var segments = manualRoutes.contains(item.id()) ? List.<TripSegment>of()
                    : reconciledTrip(tripLinks.getOrDefault(item.id(), Set.of()), tripUnits, minor);
            if (segments.isEmpty()) {
                result.add(new ExpenseRow(item.id(), item.subtype(), item.startDate(), item.endDate(), item.description(),
                        item.fields(), minor == null ? Map.of() : Map.of(TAXI, minor)));
            } else {
                segments.forEach(segment -> result.add(segmentRow(item, segment)));
            }
        }
        long confirmed = view.items().stream().map(TravelTaxiRows::confirmedTaxiMinor).filter(Objects::nonNull)
                .reduce(0L, Math::addExact);
        long projected = result.stream().map(row -> row.amounts().get(TAXI)).filter(Objects::nonNull)
                .reduce(0L, Math::addExact);
        if (confirmed != projected) throw new ArithmeticException("差旅的士费用明细与已确认金额不符");
        return List.copyOf(result);
    }

    private static Long confirmedTaxiMinor(Item item) {
        var amount = item.amounts().get(Component.TAXI);
        return amount == null ? null : amount.confirmedMinor();
    }

    private static List<TripSegment> reconciledTrip(Set<String> links, Map<String, Evidence> evidence, Long minor) {
        if (minor == null || links.size() != 1) return List.of();

        var trip = evidence.get(links.iterator().next());
        if (trip.pages().stream().anyMatch(page -> !TRIP_PARSER_VERSIONS.contains(page.parserVersion()))) {
            return List.of();
        }
        var segments = trip.pages().stream().flatMap(page -> page.segments().stream()).toList();
        if (segments.stream().anyMatch(segment -> segment.minor() == null)) return List.of();

        try {
            return segments.stream().map(TripSegment::minor).reduce(0L, Math::addExact).equals(minor)
                    ? segments : List.of();
        } catch (ArithmeticException overflow) {
            return List.of();
        }
    }

    private static ExpenseRow segmentRow(Item item, TripSegment segment) {
        var fields = new LinkedHashMap<>(item.fields());
        fields.remove("route");
        fields.remove("origin");
        fields.remove("destination");
        if (segment.origin() != null) fields.put("origin", segment.origin());
        if (segment.destination() != null) fields.put("destination", segment.destination());
        return new ExpenseRow(item.id(), item.subtype(), segment.start(), segment.end(), item.description(),
                fields, Map.of(TAXI, segment.minor()));
    }
}
