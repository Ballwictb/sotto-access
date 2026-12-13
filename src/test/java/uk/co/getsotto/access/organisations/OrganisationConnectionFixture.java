package uk.co.getsotto.access.organisations;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import uk.co.getsotto.access.sotto.ConnectionApi;

import static org.mockito.Mockito.mock;

public final class OrganisationConnectionFixture {
    private OrganisationConnectionFixture() {}

    public static OrganisationConnections withDatabase(String issuer, JdbcTemplate db, TransactionTemplate transaction) {
        return new OrganisationConnections(issuer, db, transaction, mock(CredentialKeys.class),
                mock(ConnectionApi.class), false);
    }
}
