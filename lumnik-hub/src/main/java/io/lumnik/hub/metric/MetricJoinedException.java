package io.lumnik.hub.metric;

/**
 * A delete or a re-apply of a metric an Entity joins that would break what the join reads (#2288): refused inside its
 * transaction, which rolls back whole, naming the Entity; the doors answer 409 ({@link MetricJoinedMapper}).
 */
public class MetricJoinedException extends RuntimeException {

    public MetricJoinedException(String message) {
        super(message);
    }
}
