package uk.co.getsotto.access.requests;

import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.view.RedirectView;
import uk.co.getsotto.access.identity.SottoIdentity;
import uk.co.getsotto.access.organisations.OrganisationConnections.MetadataUnavailable;

@Controller
@ConditionalOnProperty(name = "access.connections.enabled", havingValue = "true")
class NotificationController {
    private static final String NOTIFICATIONS = "/orgs/{org}/notifications";
    private final RequestNotifications notifications;

    NotificationController(RequestNotifications notifications) {
        this.notifications = notifications;
    }

    @GetMapping(NOTIFICATIONS)
    ModelAndView inbox(@PathVariable String org, @RequestParam(defaultValue = "1") int page,
            @AuthenticationPrincipal SottoIdentity actor) {
        if (page < 1) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        try {
            return new ModelAndView("notifications", Map.of(
                    "inbox", notifications.inbox(actor, org, page), "org", org, "page", page));
        } catch (AccessDeniedException | AccessRequests.EligibilityDenied denied) {
            return optOutOnly(org, HttpStatus.FORBIDDEN, "You do not have permission to view these notifications.");
        } catch (MetadataUnavailable | DataAccessResourceFailureException unavailable) {
            return optOutOnly(org, HttpStatus.SERVICE_UNAVAILABLE, "Notifications are temporarily unavailable.");
        }
    }

    @PostMapping(path = NOTIFICATIONS, consumes = "application/x-www-form-urlencoded")
    ModelAndView preference(@PathVariable String org, @RequestParam boolean enabled,
            @AuthenticationPrincipal SottoIdentity actor) {
        notifications.setEnabled(actor, org, enabled);
        if (!enabled) {
            return message(HttpStatus.OK, "In-app notifications are off for this organisation.");
        }
        var redirect = new RedirectView(NOTIFICATIONS, true);
        redirect.setStatusCode(HttpStatus.SEE_OTHER);
        return new ModelAndView(redirect);
    }

    private static ModelAndView optOutOnly(String org, HttpStatus status, String message) {
        return new ModelAndView("notifications", Map.of("org", org, "problem", message), status);
    }

    @ExceptionHandler({AccessDeniedException.class, AccessRequests.EligibilityDenied.class})
    ModelAndView forbidden() {
        return message(HttpStatus.FORBIDDEN, "You do not have permission to view these notifications.");
    }

    @ExceptionHandler({MetadataUnavailable.class, DataAccessResourceFailureException.class})
    ModelAndView unavailable() {
        return message(HttpStatus.SERVICE_UNAVAILABLE, "Notifications are temporarily unavailable. Try again shortly.");
    }

    private static ModelAndView message(HttpStatus status, String message) {
        return new ModelAndView("catalogue-message", Map.of("heading", "Notifications", "message", message), status);
    }
}
