package com.freightclub.security;

import org.hibernate.Session;
import org.hibernate.jdbc.Work;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.orm.jpa.EntityManagerHolder;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import jakarta.persistence.EntityManager;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * US-889: the user half of the session context. app.current_user_id must follow the same
 * lifecycle as app.current_tenant: bound per thread, pushed onto an already-open transaction,
 * and reset on clear() so policies fail closed.
 */
@DisplayName("TenantContextHolder user context (US-889)")
class TenantContextHolderUserContextTest {

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    @Test
    void setUserId_rejectsNull() {
        assertThatThrownBy(() -> TenantContextHolder.setUserId(null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void setUserId_rejectsBlank() {
        assertThatThrownBy(() -> TenantContextHolder.setUserId("  "))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void getCurrentUserId_withoutBinding_throws() {
        assertThatThrownBy(TenantContextHolder::getCurrentUserId)
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void getCurrentUserId_returnsBoundValue_andClearRemovesIt() {
        TenantContextHolder.setUserId("user-1");
        assertThat(TenantContextHolder.getCurrentUserId()).isEqualTo("user-1");

        TenantContextHolder.clear();

        assertThatThrownBy(TenantContextHolder::getCurrentUserId)
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void setUserId_withNoTransaction_issuesNothing() {
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic()) {
            tsm.when(TransactionSynchronizationManager::isActualTransactionActive).thenReturn(false);

            TenantContextHolder.setUserId("user-1");

            tsm.verify(TransactionSynchronizationManager::getResourceMap, never());
        }
    }

    @Test
    void setUserId_withActiveTransaction_flushesAndSetsLocalOnThatConnection() throws SQLException {
        Fixture f = new Fixture();
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic()) {
            f.activeTransaction(tsm);

            TenantContextHolder.setUserId("user-1");

            verify(f.session).flush();
            verify(f.statement).execute("SET LOCAL app.current_user_id = 'user-1'");
        }
    }

    @Test
    void setUserId_withActiveTransaction_escapesQuotes() throws SQLException {
        Fixture f = new Fixture();
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic()) {
            f.activeTransaction(tsm);

            TenantContextHolder.setUserId("o'brien");

            verify(f.statement).execute("SET LOCAL app.current_user_id = 'o''brien'");
        }
    }

    @Test
    void setUserId_withClosedSession_skipsFlushButStillSets() throws SQLException {
        Fixture f = new Fixture();
        when(f.session.isOpen()).thenReturn(false);
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic()) {
            f.activeTransaction(tsm);

            TenantContextHolder.setUserId("user-1");

            verify(f.session, never()).flush();
            verify(f.statement).execute("SET LOCAL app.current_user_id = 'user-1'");
        }
    }

    @Test
    void setUserId_withActiveTransactionButNoEntityManagerHolder_issuesNothing() {
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic()) {
            tsm.when(TransactionSynchronizationManager::isActualTransactionActive).thenReturn(true);
            tsm.when(TransactionSynchronizationManager::getResourceMap).thenReturn(Map.of("other", new Object()));

            TenantContextHolder.setUserId("user-1");

            // Nothing to assert against beyond "does not throw": no holder, no connection to touch.
            assertThat(TenantContextHolder.getCurrentUserId()).isEqualTo("user-1");
        }
    }

    @Test
    void setUserId_whenStatementFails_surfacesAsIllegalState() throws SQLException {
        Fixture f = new Fixture();
        when(f.statement.execute(anyString())).thenThrow(new SQLException("boom"));
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic()) {
            f.activeTransaction(tsm);

            assertThatThrownBy(() -> TenantContextHolder.setUserId("user-1"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("tenant context");
        }
    }

    @Test
    void clear_withActiveTransaction_resetsTenantAndUser() throws SQLException {
        Fixture f = new Fixture();
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic()) {
            f.activeTransaction(tsm);

            TenantContextHolder.clear();

            verify(f.statement).execute("RESET app.current_tenant");
            verify(f.statement).execute("RESET app.current_user_id");
        }
    }

    @Test
    void clear_swallowsFailureOnAbortedTransaction() throws SQLException {
        Fixture f = new Fixture();
        when(f.statement.execute(anyString())).thenThrow(new SQLException("transaction aborted"));
        try (MockedStatic<TransactionSynchronizationManager> tsm = mockStatic()) {
            f.activeTransaction(tsm);

            TenantContextHolder.clear();   // must not throw

            verify(f.statement, times(1)).execute(anyString());
        }
    }

    // ---------------------------------------------------------------- helpers

    private static MockedStatic<TransactionSynchronizationManager> mockStatic() {
        return org.mockito.Mockito.mockStatic(TransactionSynchronizationManager.class);
    }

    private static final class Fixture {
        final Session session = mock(Session.class);
        final Statement statement = mock(Statement.class);
        final EntityManagerHolder holder = mock(EntityManagerHolder.class);

        Fixture() throws SQLException {
            EntityManager em = mock(EntityManager.class);
            Connection connection = mock(Connection.class);
            when(holder.getEntityManager()).thenReturn(em);
            when(em.unwrap(Session.class)).thenReturn(session);
            when(session.isOpen()).thenReturn(true);
            when(connection.createStatement()).thenReturn(statement);
            doAnswer(inv -> {
                ((Work) inv.getArgument(0)).execute(connection);
                return null;
            }).when(session).doWork(org.mockito.ArgumentMatchers.any(Work.class));
        }

        void activeTransaction(MockedStatic<TransactionSynchronizationManager> tsm) {
            tsm.when(TransactionSynchronizationManager::isActualTransactionActive).thenReturn(true);
            tsm.when(TransactionSynchronizationManager::getResourceMap).thenReturn(Map.of("emf", holder));
        }
    }
}
