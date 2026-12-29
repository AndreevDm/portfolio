package name.abuchen.portfolio.rest.internal;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

import name.abuchen.portfolio.model.Account;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.CostMethod;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.TaxesAndFees;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.snapshot.filter.PortfolioClientFilter;
import name.abuchen.portfolio.snapshot.trades.TradeGrouping;

/**
 * The query parameters shared by the calculation endpoints. They accumulate
 * their violations into one list rather than throwing, so that a handler reports
 * every actionable problem in a single 400 and an agent self-corrects in one
 * round-trip.
 * <p/>
 * A parse that fails returns null - never a default. A value that never parsed
 * must not be judged by a later constraint, which would put a second, spurious
 * error on the same field.
 */
public final class CalcParams
{
    private CalcParams()
    {
    }

    public static LocalDate date(String field, String value, List<ApiException.FieldError> errors)
    {
        try
        {
            return LocalDate.parse(value);
        }
        catch (DateTimeParseException e)
        {
            errors.add(new ApiException.FieldError(field, "invalid-value", //$NON-NLS-1$
                            field + " must be an ISO 8601 date (YYYY-MM-DD)")); //$NON-NLS-1$
            return null;
        }
    }

    /** the required opening date of an interval */
    public static LocalDate openingDate(String value, List<ApiException.FieldError> errors)
    {
        if (value == null)
        {
            errors.add(new ApiException.FieldError("openingDate", "required", "openingDate is required")); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
            return null;
        }

        return date("openingDate", value, errors); //$NON-NLS-1$
    }

    /** the closing date of an interval, defaulting to today when absent */
    public static LocalDate closingDate(String value, List<ApiException.FieldError> errors)
    {
        return value == null ? LocalDate.now() : date("closingDate", value, errors); //$NON-NLS-1$
    }

    /**
     * The range constraint depends on the two dates having parsed and on nothing
     * else, so it accumulates with the other violations instead of hiding behind
     * them. Skipped when either date is absent or unparseable - the constraint
     * cannot be judged then.
     */
    public static void requireRange(LocalDate openingDate, LocalDate closingDate,
                    List<ApiException.FieldError> errors)
    {
        if (openingDate != null && closingDate != null && !openingDate.isBefore(closingDate))
            errors.add(new ApiException.FieldError("closingDate", "invalid-range", //$NON-NLS-1$ //$NON-NLS-2$
                            "closingDate must be after openingDate")); //$NON-NLS-1$
    }

    /**
     * The currency a whole report is expressed in, defaulting to the file's
     * base currency. Request and response call it by the same name, so that a
     * client reading {@code reportingCurrency} out of a payload knows what to
     * send back; the two other currency concepts - one amount's {@code
     * currency} and an entity's own {@code currencyCode} - keep theirs.
     */
    public static String reportingCurrency(Client client, String value, List<ApiException.FieldError> errors)
    {
        if (value == null)
            return client.getBaseCurrency();

        if (CurrencyUnit.getInstance(value) == null)
        {
            errors.add(new ApiException.FieldError("reportingCurrency", "unknown-currency", //$NON-NLS-1$ //$NON-NLS-2$
                            value + " is not a known currency")); //$NON-NLS-1$
            return client.getBaseCurrency();
        }

        return value;
    }

    public static CostMethod costMethod(String value, List<ApiException.FieldError> errors)
    {
        if (value == null || "fifo".equals(value)) //$NON-NLS-1$
            return CostMethod.FIFO;

        if ("moving-average".equals(value)) //$NON-NLS-1$
            return CostMethod.MOVING_AVERAGE;

        errors.add(new ApiException.FieldError("costMethod", "invalid-value", //$NON-NLS-1$ //$NON-NLS-2$
                        "costMethod must be fifo or moving-average")); //$NON-NLS-1$
        return CostMethod.FIFO;
    }

    public static String wireName(CostMethod costMethod)
    {
        return switch (costMethod)
        {
            case FIFO -> "fifo"; //$NON-NLS-1$
            case MOVING_AVERAGE -> "moving-average"; //$NON-NLS-1$
        };
    }

    public static TaxesAndFees taxesAndFees(String value, List<ApiException.FieldError> errors)
    {
        if (value == null || "included".equals(value)) //$NON-NLS-1$
            return TaxesAndFees.INCLUDED;

        if ("excluded".equals(value)) //$NON-NLS-1$
            return TaxesAndFees.NOT_INCLUDED;

        errors.add(new ApiException.FieldError("taxesAndFees", "invalid-value", //$NON-NLS-1$ //$NON-NLS-2$
                        "taxesAndFees must be included or excluded")); //$NON-NLS-1$
        return TaxesAndFees.INCLUDED;
    }

    public static String wireName(TaxesAndFees taxesAndFees)
    {
        return taxesAndFees.isIncluded() ? "included" : "excluded"; //$NON-NLS-1$ //$NON-NLS-2$
    }

    /**
     * Trade grouping, parsed strictly because {@link TradeGrouping#fromString}
     * falls back to COMBINED for unknown names.
     */
    public static TradeGrouping grouping(String value, List<ApiException.FieldError> errors)
    {
        if (value == null || "combined".equals(value)) //$NON-NLS-1$
            return TradeGrouping.COMBINED;

        if ("per-lot".equals(value)) //$NON-NLS-1$
            return TradeGrouping.PER_LOT;

        errors.add(new ApiException.FieldError("grouping", "invalid-value", //$NON-NLS-1$ //$NON-NLS-2$
                        "grouping must be combined or per-lot")); //$NON-NLS-1$
        return TradeGrouping.COMBINED;
    }

    public static String wireName(TradeGrouping grouping)
    {
        return switch (grouping)
        {
            case COMBINED -> "combined"; //$NON-NLS-1$
            case PER_LOT -> "per-lot"; //$NON-NLS-1$
        };
    }

    /**
     * A filtered view of the client restricted to specific cash and/or
     * investment accounts, along with the resolved UUID lists echoed in the
     * response when filtered.
     */
    public record FilteredScope(Client client, List<String> cashAccountUuids, List<String> investmentAccountUuids)
    {
        public boolean isFiltered()
        {
            return !cashAccountUuids.isEmpty() || !investmentAccountUuids.isEmpty();
        }
    }

    /**
     * Optionally narrows {@code client} to the specified cash accounts and/or
     * investment accounts (portfolios) via {@link PortfolioClientFilter}. When
     * both parameters are absent, returns {@code client} unchanged.
     */
    public static FilteredScope filterClient(Client client, String cashAccountsParam, String investmentAccountsParam,
                    List<ApiException.FieldError> errors)
    {
        if (cashAccountsParam == null && investmentAccountsParam == null)
            return new FilteredScope(client, List.of(), List.of());

        var accounts = new ArrayList<Account>();
        var accountUuids = new ArrayList<String>();
        if (cashAccountsParam != null)
        {
            for (var uuid : parseUuidList("cashAccounts", cashAccountsParam, errors)) //$NON-NLS-1$
            {
                var found = client.getAccounts().stream().filter(a -> a.getUUID().equals(uuid)).findFirst();
                if (found.isPresent())
                {
                    accounts.add(found.get());
                    accountUuids.add(uuid);
                }
                else
                {
                    errors.add(new ApiException.FieldError("cashAccounts", "unknown-entity", //$NON-NLS-1$ //$NON-NLS-2$
                                    "no cash account with uuid " + uuid)); //$NON-NLS-1$
                }
            }
        }

        var portfolios = new ArrayList<Portfolio>();
        var portfolioUuids = new ArrayList<String>();
        if (investmentAccountsParam != null)
        {
            for (var uuid : parseUuidList("investmentAccounts", investmentAccountsParam, errors)) //$NON-NLS-1$
            {
                var found = client.getPortfolios().stream().filter(p -> p.getUUID().equals(uuid)).findFirst();
                if (found.isPresent())
                {
                    portfolios.add(found.get());
                    portfolioUuids.add(uuid);
                }
                else
                {
                    errors.add(new ApiException.FieldError("investmentAccounts", "unknown-entity", //$NON-NLS-1$ //$NON-NLS-2$
                                    "no investment account with uuid " + uuid)); //$NON-NLS-1$
                }
            }
        }

        if (!errors.isEmpty())
            return new FilteredScope(client, List.copyOf(accountUuids), List.copyOf(portfolioUuids));

        var filtered = new PortfolioClientFilter(portfolios, accounts).filter(client);
        return new FilteredScope(filtered, List.copyOf(accountUuids), List.copyOf(portfolioUuids));
    }

    private static List<String> parseUuidList(String field, String value, List<ApiException.FieldError> errors)
    {
        var result = new LinkedHashSet<String>();
        if (value.isBlank())
        {
            errors.add(new ApiException.FieldError(field, "invalid-value", field + " must not be empty")); //$NON-NLS-1$ //$NON-NLS-2$
            return List.of();
        }
        for (var token : value.split(",", -1)) //$NON-NLS-1$
        {
            var trimmed = token.trim();
            if (trimmed.isEmpty())
                errors.add(new ApiException.FieldError(field, "invalid-value", field + " contains an empty entry")); //$NON-NLS-1$ //$NON-NLS-2$
            else
                result.add(trimmed);
        }
        return List.copyOf(result);
    }
}
