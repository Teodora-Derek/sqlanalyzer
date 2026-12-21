package com.sofiauni.sqlanalyzer.analyzer.interception;

import com.sofiauni.sqlanalyzer.analyzer.collector.EventCollector;
import net.ttddyy.dsproxy.ExecutionInfo;
import net.ttddyy.dsproxy.QueryInfo;
import net.ttddyy.dsproxy.listener.QueryExecutionListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Interception point (section 4.4 step 1). Implemented as a {@code datasource-proxy}
 * listener so every JDBC execution — regardless of whether it originates from JPA/Hibernate,
 * JOOQ or plain JDBC — is observed at the {@code DataSource} layer, above the driver.
 *
 * <p>datasource-proxy does not guard its listeners, so anything thrown here would fail the
 * application's query. {@link #afterQuery} therefore never throws because of an analyzer failure.
 */
public class QueryEventListener implements QueryExecutionListener {

    private static final Logger LOG = LoggerFactory.getLogger(QueryEventListener.class);

    private final EventCollector collector;
    private final AtomicBoolean failureLogged = new AtomicBoolean();

    public QueryEventListener(EventCollector collector) {
        this.collector = collector;
    }

    @Override
    public void beforeQuery(ExecutionInfo execInfo, List<QueryInfo> queryInfoList) {
        // No work before execution; timing is provided by datasource-proxy after the call.
    }

    @Override
    public void afterQuery(ExecutionInfo execInfo, List<QueryInfo> queryInfoList) {
        try {
            capture(execInfo, queryInfoList);
        } catch (Exception | LinkageError | StackOverflowError e) {
            logFailure(e);
        }
    }

    private void capture(ExecutionInfo execInfo, List<QueryInfo> queryInfoList) {
        long durationNs = execInfo.getElapsedTime() * 1_000_000L;
        long rowCount = extractRowCount(execInfo);
        String transactionId = String.valueOf(execInfo.getConnectionId());

        for (QueryInfo queryInfo : queryInfoList) {
            collector.collect(queryInfo.getQuery(), durationNs, rowCount, transactionId);
        }
    }

    /** Logs only the error class and location: the SQL or an error message may hold personal data. */
    private void logFailure(Throwable error) {
        StackTraceElement[] stack = error.getStackTrace();
        Object location = stack.length > 0 ? stack[0] : "unknown";
        if (failureLogged.compareAndSet(false, true)) {
            LOG.warn("SQL analyzer failed to capture a query; the query itself is not affected. "
                    + "Further failures are logged at DEBUG [error={}, at={}]", error.getClass().getName(), location);
        } else {
            LOG.debug("SQL analyzer failed to capture a query [error={}, at={}]", error.getClass().getName(), location);
        }
    }

    private long extractRowCount(ExecutionInfo execInfo) {
        Object result = execInfo.getResult();
        if (result instanceof Integer affected) {
            return affected.longValue();
        }
        if (result instanceof Long affected) {
            return affected;
        }
        if (result instanceof int[] batch) {
            long sum = 0;
            for (int value : batch) {
                if (value > 0) {
                    sum += value;
                }
            }
            return sum;
        }
        return -1;
    }
}
