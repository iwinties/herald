package co.tbrkr.herald;

import java.util.List;
import java.util.Map;

/**
 * Pure request/response mapping for Google Play purchase verification via {@code /v1/play/verify}.
 */
final class PlayVerify {
    static final String PRO = "herald_pro";
    static final String SUPPORTER = "herald_supporter";

    enum Outcome {
        ACTIVATED,
        PENDING,
        REFUNDED,
        UNKNOWN,
        RETRY
    }

    static final class Result {
        final Outcome outcome;
        final String token;
        final String id;

        Result(Outcome outcome, String token, String id) {
            this.outcome = outcome;
            this.token = token;
            this.id = id;
        }
    }

    static String requestBody(String packageName, String productId, String purchaseToken) {
        return Json.stringify(Json.fields(
                "package_name", packageName,
                "product_id", productId,
                "purchase_token", purchaseToken));
    }

    static Result fromResponse(Map<String, Object> res) {
        if (res != null && Boolean.TRUE.equals(res.get("ok"))) {
            Object tok = res.get("token");
            Object id = res.get("id");
            if (tok instanceof String && ((String) tok).startsWith("HRLD1.")
                    && id instanceof String && ((String) id).startsWith("gp_")) {
                return new Result(Outcome.ACTIVATED, (String) tok, (String) id);
            }
        }
        return new Result(Outcome.RETRY, null, null);
    }

    static Result fromStatus(int httpStatus) {
        switch (httpStatus) {
            case 409:
                return new Result(Outcome.PENDING, null, null);
            case 410:
                return new Result(Outcome.REFUNDED, null, null);
            case 400:
                return new Result(Outcome.UNKNOWN, null, null);
            default:
                return new Result(Outcome.RETRY, null, null);
        }
    }

    /** The product a purchase was sold under, or null when it is neither of the two. */
    static String soldProduct(List<String> products) {
        if (products == null) return null;
        if (products.contains(PRO)) return PRO;
        return products.contains(SUPPORTER) ? SUPPORTER : null;
    }

    static String message(Outcome outcome) {
        switch (outcome == null ? Outcome.RETRY : outcome) {
            case PENDING:
                return "Payment pending. Herald Pro unlocks when Google Play confirms it.";
            case REFUNDED:
                return "Google Play reports this purchase as canceled or refunded.";
            case UNKNOWN:
                return "Google Play doesn't recognize this purchase. Select Restore purchase to try again.";
            case ACTIVATED:
                return "Herald Pro is active.";
            case RETRY:
            default:
                return "Can't reach herald.tbrkr.co. Herald will retry. Select Restore purchase to try now.";
        }
    }

    private PlayVerify() {}
}
