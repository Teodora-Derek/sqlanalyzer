package com.sofiauni.sqlanalyzer.analyzer;

import com.sofiauni.sqlanalyzer.analyzer.collector.EventCollector;
import com.sofiauni.sqlanalyzer.analyzer.interception.QueryEventListener;
import net.ttddyy.dsproxy.ExecutionInfo;
import net.ttddyy.dsproxy.QueryInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

@ExtendWith(OutputCaptureExtension.class)
class QueryEventListenerTest {

    private static final String SQL = "select secret from t";

    private static QueryEventListener listenerFailingWith(Throwable failure) {
        return new QueryEventListener(new EventCollector(null, null, null, null) {
            @Override
            public void collect(String rawSql, long durationNs, long rowCount, String transactionId) {
                QueryEventListenerTest.<RuntimeException>sneakyThrow(failure);
            }
        });
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> void sneakyThrow(Throwable failure) throws T {
        throw (T) failure;
    }

    private static void runQuery(QueryEventListener listener) {
        listener.afterQuery(new ExecutionInfo(), List.of(new QueryInfo(SQL)));
    }

    @Test
    void analyzerFailureNeverReachesTheQuery() {
        assertThatCode(() -> runQuery(listenerFailingWith(new IllegalStateException("boom")))).doesNotThrowAnyException();
        assertThatCode(() -> runQuery(listenerFailingWith(new StackOverflowError()))).doesNotThrowAnyException();
        assertThatCode(() -> runQuery(listenerFailingWith(new NoClassDefFoundError("x")))).doesNotThrowAnyException();
    }

    @Test
    void failureIsWarnedOnceAndNeverLogsSql(CapturedOutput output) {
        QueryEventListener listener = listenerFailingWith(new IllegalStateException("failed on " + SQL));

        runQuery(listener);
        runQuery(listener);

        assertThat(output.getAll()).containsOnlyOnce("the query itself is not affected");
        assertThat(output.getAll()).doesNotContain(SQL);
    }
}
