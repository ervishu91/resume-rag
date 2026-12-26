package resume;

import java.util.*;

final class EvalMetrics {
    static Set<String> normalized(Collection<String> values) {
        var set = new TreeSet<String>();
        for (String s : values) set.add(s.strip().toLowerCase(Locale.ROOT));
        return set;
    }

    static class Counts {
        int hits, expected, predicted;
        void add(Collection<String> gold, Collection<String> actual) {
            var wanted = normalized(gold);
            var got = normalized(actual);
            expected += wanted.size();
            predicted += got.size();
            got.retainAll(wanted);
            hits += got.size();
        }
        void report(Map<String,Double> scores, String prefix) {
            scores.put(prefix+"Precision", predicted == 0 ? 0 : (double) hits / predicted);
            scores.put(prefix+"Recall", expected == 0 ? 0 : (double) hits / expected);
            scores.put(prefix+"F1", expected + predicted == 0 ? 0 : 2.0 * hits / (expected + predicted));
        }
    }

    static double ndcg(List<String> order, Map<String,Integer> grades) {
        if (!grades.keySet().equals(new HashSet<>(order)) || order.size() != grades.size())
            throw new IllegalArgumentException("Incomplete or duplicate ranking");
        var ideal = grades.values().stream().sorted(Comparator.reverseOrder()).toList();
        double actual = 0, best = 0;
        for (int i = 0; i < Math.min(5, order.size()); i++) {
            double discount = Math.log(i + 2);
            actual += (Math.pow(2, grades.get(order.get(i))) - 1) / discount;
            best += (Math.pow(2, ideal.get(i)) - 1) / discount;
        }
        if (best == 0) throw new IllegalArgumentException("Missing positive relevance grades");
        return actual / best;
    }

    static double percentile(List<Double> values, double fraction) {
        return values.stream().sorted().toList().get((int)Math.ceil(values.size() * fraction) - 1);
    }

    static boolean regressed(String metric, double current, double previous) {
        if (metric.endsWith("Ms")) return false; // machine-dependent, informational
        return metric.equals("hallucinationRate") ? current > previous + .02 : current < previous - .02;
    }
}
