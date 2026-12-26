package resume;

import java.io.IOException;
import java.util.*;

import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.search.DocIdSetIterator;
import org.apache.lucene.util.VectorUtil;

final class JobMatcher {
    record Result(String filename, double score, double semanticSimilarity, String name, String email, String phone,
                  Set<String> requiredSkills, Set<String> matchingSkills, Set<String> missingSkills,
                  Double skillMatchPercentage) {}

    // Each JD passage gets one vote, regardless of how many chunks a resume contains.
    private static final class Candidate {
        final double[] best;
        Candidate(int size) {
            best = new double[size];
            Arrays.fill(best, -1);
        }
    }

    static List<Result> rank(DirectoryReader reader, List<float[]> queries,
                             Set<String> required, Map<String, Extractor.Profile> profiles) throws IOException {
        Map<String, Candidate> candidates = new HashMap<>();
        for (var segment : reader.leaves()) {
            var leaf = segment.reader();
            var live = leaf.getLiveDocs();
            var vectors = leaf.getFloatVectorValues("vector");
            if (vectors == null) continue;
            var fields = leaf.storedFields();
            for (int id = vectors.nextDoc(); id != DocIdSetIterator.NO_MORE_DOCS; id = vectors.nextDoc()) {
                if (live != null && !live.get(id)) continue;
                var doc = fields.document(id);
                var candidate = candidates.computeIfAbsent(doc.get("file"), key -> new Candidate(queries.size()));
                float[] embedding = vectors.vectorValue();
                for (int i = 0; i < queries.size(); i++) {
                    double similarity = VectorUtil.cosine(queries.get(i), embedding);
                    candidate.best[i] = Math.max(candidate.best[i], Math.min(1, similarity));
                }
            }
        }
        return candidates.entrySet().stream()
                .map(e -> result(e.getKey(), e.getValue(), required, profiles.get(e.getKey())))
                .sorted(Comparator.comparingDouble(Result::score).reversed().thenComparing(Result::filename))
                .toList();
    }

    // Put both components on [0,1]. No extracted requirements means no skill penalty.
    static double score(double cosine, int matched, int required) {
        double semantic = (cosine + 1) / 2;
        return required == 0 ? semantic : (semantic + (double) matched / required) / 2;
    }

    private static Result result(String file, Candidate candidate, Set<String> required, Extractor.Profile profile) {
        var known = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        known.addAll(profile.skills());
        Set<String> matched = new TreeSet<>(), missing = new TreeSet<>();
        for (String skill : required) (known.contains(skill) ? matched : missing).add(skill);
        Double coverage = required.isEmpty() ? null : Math.round(10000.0 * matched.size() / required.size()) / 100.0;
        double cosine = Arrays.stream(candidate.best).average().orElseThrow();
        return new Result(file, score(cosine, matched.size(), required.size()), cosine,
                profile.name(), profile.email(), profile.phone(), required, matched, missing, coverage);
    }
}
