package de.tum.cit.aet.artemis.quiz.benchmark;

import javax.sql.DataSource;

import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;

import com.zaxxer.hikari.HikariDataSource;

/**
 * Installs {@link JdbcActivityRecorder} below the connection pool of the test context.
 * <p>
 * The post processor implements {@link Ordered}, so Spring applies it before the unordered pooling post processor of
 * {@code TestDataSourcePoolConfig}. It therefore wraps the database's own data source, and HikariCP then pools the recording
 * connections. The data source bean stays a {@link HikariDataSource}, which other beans expect.
 */
@TestConfiguration(proxyBeanMethods = false)
public class JdbcActivityRecorderConfiguration {

    @Bean
    static BeanPostProcessor jdbcActivityRecordingPostProcessor() {
        return new RecordingPostProcessor();
    }

    private static final class RecordingPostProcessor implements BeanPostProcessor, Ordered {

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) {
            if ("dataSource".equals(beanName) && bean instanceof DataSource dataSource && !(bean instanceof HikariDataSource)) {
                return JdbcActivityRecorder.INSTANCE.wrap(dataSource);
            }
            return bean;
        }

        @Override
        public int getOrder() {
            return Ordered.HIGHEST_PRECEDENCE;
        }
    }
}
