package com.samwan.kibetipay.notification.internal;

/**
 * Customer wording for loan notifications. Names the product and amount the customer recognises,
 * never the internal loan id. {@code product} and {@code amount} may be {@code null} when the loan
 * could not be looked up; the message then stays correct, just less specific.
 */
final class LoanMessages {

    private LoanMessages() {
    }

    static String eligibilityRequested(String agentName) {
        String who = agentName == null || agentName.isBlank() ? "Your agent" : agentName;
        return who + " wants to see how much you can borrow. Go to Loans to allow or deny the request.";
    }

    static String offered(String product, String principal) {
        String what = principal == null ? "a " + name(product) : "a " + name(product) + " of " + principal;
        return "You have an offer for " + what + ". Review the terms before you accept or decline.";
    }

    static String disbursed(String product, String principal) {
        String what = principal == null ? "Your " + name(product) : "Your " + name(product) + " of " + principal;
        return what + " has been paid into your wallet.";
    }

    static String declinedByBorrower(String product) {
        return "You declined the " + name(product) + " offer.";
    }

    /** Deliberately gives no reasons: they come from the credit model and stay internal. */
    static String declined(String product) {
        return "Your application for a " + name(product) + " was not approved.";
    }

    static String repaymentReceived(String product, String amount) {
        String paid = amount == null ? "your repayment" : "your repayment of " + amount;
        return "We received " + paid + " for your " + name(product) + ".";
    }

    static String repaid(String product) {
        return "Your " + name(product) + " is fully repaid. Thank you!";
    }

    private static String name(String product) {
        return product == null || product.isBlank() ? "loan" : product;
    }
}
