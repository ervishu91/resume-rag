package resume;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class EvalMetricsTest {
    @Test void setsAreCaseInsensitiveAndMicroAveraged() {
        var counts = new EvalMetrics.Counts();
        counts.add(List.of("Java","SQL"), List.of(" java ","JAVA","Python"));
        counts.add(List.of("AWS"),List.of());
        Map<String,Double> metrics = new HashMap<>();
        counts.report(metrics,"skill");
        assertEquals(.5,metrics.get("skillPrecision"));
        assertEquals(1.0/3,metrics.get("skillRecall"));
        assertEquals(.4,metrics.get("skillF1"));
    }

    @Test void rankDiscountAndValidation() {
        var labels = Map.of("a",3,"b",0);
        assertEquals(1,EvalMetrics.ndcg(List.of("a","b"),labels));
        assertEquals(Math.log(2)/Math.log(3),EvalMetrics.ndcg(List.of("b","a"),labels),1e-9);
        assertThrows(IllegalArgumentException.class,()->EvalMetrics.ndcg(List.of("a","a"),labels));
    }

    @Test void regressionDirectionAndLatency() {
        assertTrue(EvalMetrics.regressed("recallAtK",.90,.95));
        assertTrue(EvalMetrics.regressed("hallucinationRate",.10,.05));
        assertFalse(EvalMetrics.regressed("hallucinationRate",.01,.05));
        assertFalse(EvalMetrics.regressed("p95Ms",300,10));
        assertEquals(10,EvalMetrics.percentile(List.of(10.,1.,2.),.95));
    }
}
