import java.util.Currency;

class CurrencyScales {
    public static void main(String[] args) {
        for (Currency currency : Currency.getAvailableCurrencies()) {
            System.out.println(currency.getCurrencyCode() + " " + currency.getDefaultFractionDigits());
        }
    }
}
