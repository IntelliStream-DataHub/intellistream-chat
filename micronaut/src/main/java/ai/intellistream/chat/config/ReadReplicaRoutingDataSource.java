/*
 * Copyright 2026 IntelliStream AS
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.intellistream.chat.config;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Objects;
import java.util.logging.Logger;

/**
 * Lazy-checkout routing {@link DataSource} that sends {@code @ReadOnly} / {@code executeRead}
 * transactions to a Postgres read replica and everything else (writes, {@code executeWrite},
 * Flyway migrations, raw JDBC) to the primary.
 *
 * <p>Deliberately does <b>not</b> implement Micronaut Data's {@code DelegatingDataSource}, because
 * {@code DefaultDataSourceConnectionOperations} unwraps {@code DelegatingDataSource} before
 * opening connections. Micronaut opens a connection handle first and then calls
 * {@link Connection#setReadOnly(boolean)} inside {@code setupConnection}; deferring physical
 * pool checkout until the first real JDBC operation lets the read-only flag decide the pool,
 * mirroring Spring's {@code LazyConnectionDataSourceProxy}.
 */
public final class ReadReplicaRoutingDataSource implements DataSource {

    private final DataSource writer;
    private final DataSource reader;

    public ReadReplicaRoutingDataSource(DataSource writer, DataSource reader) {
        this.writer = Objects.requireNonNull(writer, "writer");
        this.reader = Objects.requireNonNull(reader, "reader");
    }

    public DataSource getWriterDataSource() {
        return writer;
    }

    public DataSource getReaderDataSource() {
        return reader;
    }

    @Override
    public Connection getConnection() throws SQLException {
        return newProxy(null, null);
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        return newProxy(username, password);
    }

    private Connection newProxy(String username, String password) {
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                new LazyRoutingConnectionHandler(writer, reader, username, password));
    }

    @Override
    public PrintWriter getLogWriter() throws SQLException {
        return writer.getLogWriter();
    }

    @Override
    public void setLogWriter(PrintWriter out) throws SQLException {
        writer.setLogWriter(out);
    }

    @Override
    public void setLoginTimeout(int seconds) throws SQLException {
        writer.setLoginTimeout(seconds);
    }

    @Override
    public int getLoginTimeout() throws SQLException {
        return writer.getLoginTimeout();
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
        return writer.getParentLogger();
    }

    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
        if (iface.isInstance(this)) {
            return iface.cast(this);
        }
        return writer.unwrap(iface);
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) throws SQLException {
        return iface.isInstance(this) || writer.isWrapperFor(iface);
    }

    private static final class LazyRoutingConnectionHandler implements InvocationHandler {

        private final DataSource writer;
        private final DataSource reader;
        private final String username;
        private final String password;

        private Boolean readOnly;
        private Boolean autoCommit;
        private Integer transactionIsolation;
        private boolean closed;
        private boolean materializedFromReadOnlyReader;
        private Connection target;

        LazyRoutingConnectionHandler(DataSource writer, DataSource reader,
                                     String username, String password) {
            this.writer = writer;
            this.reader = reader;
            this.username = username;
            this.password = password;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            int argc = args == null ? 0 : args.length;

            if (argc == 0) {
                switch (name) {
                    case "toString" -> {
                        return "ReadReplicaLazyConnection[readOnly=" + readOnly
                                + ", materialized=" + (target != null) + "]";
                    }
                    case "hashCode" -> {
                        return System.identityHashCode(proxy);
                    }
                    case "isClosed" -> {
                        return closed || (target != null && target.isClosed());
                    }
                    case "close" -> {
                        closeTarget();
                        return null;
                    }
                    case "isReadOnly" -> {
                        if (target != null) return target.isReadOnly();
                        return Boolean.TRUE.equals(readOnly);
                    }
                    case "getAutoCommit" -> {
                        if (target != null) return target.getAutoCommit();
                        return autoCommit == null || autoCommit;
                    }
                    case "getTransactionIsolation" -> {
                        if (target != null) return target.getTransactionIsolation();
                        return transactionIsolation != null
                                ? transactionIsolation
                                : Connection.TRANSACTION_READ_COMMITTED;
                    }
                    case "commit" -> {
                        checkNotClosed();
                        if (target != null) target.commit();
                        return null;
                    }
                    case "rollback" -> {
                        checkNotClosed();
                        if (target != null) target.rollback();
                        return null;
                    }
                    case "getWarnings" -> {
                        checkNotClosed();
                        return target != null ? target.getWarnings() : null;
                    }
                    case "clearWarnings" -> {
                        checkNotClosed();
                        if (target != null) target.clearWarnings();
                        return null;
                    }
                    default -> { /* fall through to materialize */ }
                }
            } else if (argc == 1) {
                switch (name) {
                    case "equals" -> {
                        return proxy == args[0];
                    }
                    case "setReadOnly" -> {
                        checkNotClosed();
                        boolean ro = (Boolean) args[0];
                        this.readOnly = ro;
                        if (target != null) {
                            // Suppress post-transaction setReadOnly(false) cleanup on connections
                            // from a dedicated read-only replica pool (avoids 2 extra SQL
                            // round-trips per @ReadOnly tx, matching Spring's LazyConnectionDataSourceProxy).
                            if (!(materializedFromReadOnlyReader && !ro)) {
                                target.setReadOnly(ro);
                            }
                        }
                        return null;
                    }
                    case "setAutoCommit" -> {
                        checkNotClosed();
                        boolean ac = (Boolean) args[0];
                        this.autoCommit = ac;
                        if (target != null) {
                            target.setAutoCommit(ac);
                        }
                        return null;
                    }
                    case "setTransactionIsolation" -> {
                        checkNotClosed();
                        int level = (Integer) args[0];
                        this.transactionIsolation = level;
                        if (target != null) {
                            target.setTransactionIsolation(level);
                        }
                        return null;
                    }
                    case "isWrapperFor" -> {
                        checkNotClosed();
                        Class<?> iface = (Class<?>) args[0];
                        if (iface.isInstance(proxy)) return true;
                        return materialize().isWrapperFor(iface);
                    }
                    case "unwrap" -> {
                        checkNotClosed();
                        Class<?> iface = (Class<?>) args[0];
                        if (iface.isInstance(proxy)) return iface.cast(proxy);
                        return materialize().unwrap(iface);
                    }
                    default -> { /* fall through to materialize */ }
                }
            }

            checkNotClosed();
            Connection physical = materialize();
            try {
                return method.invoke(physical, args);
            } catch (InvocationTargetException e) {
                throw e.getTargetException();
            }
        }

        private void checkNotClosed() throws SQLException {
            if (closed) {
                throw new SQLException("Connection is closed");
            }
        }

        private Connection materialize() throws SQLException {
            checkNotClosed();
            if (target != null) {
                return target;
            }
            boolean useReader = Boolean.TRUE.equals(readOnly);
            DataSource chosen = useReader ? reader : writer;
            Connection physical = username != null
                    ? chosen.getConnection(username, password)
                    : chosen.getConnection();
            try {
                boolean initiallyReadOnly = physical.isReadOnly();
                if (readOnly != null && initiallyReadOnly != readOnly) {
                    physical.setReadOnly(readOnly);
                }
                if (transactionIsolation != null && physical.getTransactionIsolation() != transactionIsolation) {
                    physical.setTransactionIsolation(transactionIsolation);
                }
                if (autoCommit != null && physical.getAutoCommit() != autoCommit) {
                    physical.setAutoCommit(autoCommit);
                }
                this.materializedFromReadOnlyReader = useReader && initiallyReadOnly;
            } catch (Throwable t) {
                try {
                    physical.close();
                } catch (Throwable suppressed) {
                    t.addSuppressed(suppressed);
                }
                throw t;
            }
            this.target = physical;
            return physical;
        }

        private void closeTarget() throws SQLException {
            if (closed) return;
            closed = true;
            Connection physical = target;
            target = null;
            if (physical != null) {
                physical.close();
            }
        }
    }
}
