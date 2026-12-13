package uk.co.getsotto.access.requests;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import uk.co.getsotto.access.identity.SottoIdentity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class NotificationControllerTest {
    private final SottoIdentity actor = new SottoIdentity("https://sotto.test/integrations/access/oidc", "alice");
    private final RequestNotifications notifications = mock(RequestNotifications.class);
    private final NotificationController controller = new NotificationController(notifications);

    @Test
    void databaseReadFailureKeepsTheOptOutFormAvailable() {
        when(notifications.inbox(actor, "org", 1))
                .thenThrow(new DataAccessResourceFailureException("database unavailable"));
        var result = controller.inbox("org", 1, actor);
        assertThat(result.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(result.getViewName()).isEqualTo("notifications");
        assertThat(result.getModel()).containsEntry("org", "org").containsKey("problem").doesNotContainKey("inbox");
    }

    @Test
    void failedOptOutDoesNotReturnConfirmation() {
        doThrow(new DataAccessResourceFailureException("database unavailable"))
                .when(notifications).setEnabled(actor, "org", false);
        assertThatThrownBy(() -> controller.preference("org", false, actor))
                .isInstanceOf(DataAccessResourceFailureException.class);
    }
}
