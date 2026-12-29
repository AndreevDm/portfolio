package name.abuchen.portfolio.rest.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import name.abuchen.portfolio.model.Account;
import name.abuchen.portfolio.model.AccountTransaction;
import name.abuchen.portfolio.model.AccountTransferEntry;
import name.abuchen.portfolio.model.BuySellEntry;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.CrossEntry;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.PortfolioTransferEntry;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.Transaction;
import name.abuchen.portfolio.model.Transaction.Unit;
import name.abuchen.portfolio.model.TransactionPair;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Values;

/**
 * Lists, inspects, creates, patches and deletes stored transactions in an open
 * portfolio file.
 * <p/>
 * Cross-entries ({@link BuySellEntry}, {@link AccountTransferEntry},
 * {@link PortfolioTransferEntry}) are presented as a single canonical event
 * anchored on one leg's UUID (portfolio leg for buy/sell, source leg for
 * transfers) with {@code linkedUuid} pointing at the other leg. Lookup by
 * either UUID resolves the same event, and mutations keep both legs consistent.
 */
@SuppressWarnings("nls")
public final class TransactionsHandler
{
    private static final Set<AccountTransaction.Type> SIMPLE_ACCOUNT_TYPES = EnumSet.of( //
                    AccountTransaction.Type.DEPOSIT, //
                    AccountTransaction.Type.REMOVAL, //
                    AccountTransaction.Type.INTEREST, //
                    AccountTransaction.Type.INTEREST_CHARGE, //
                    AccountTransaction.Type.DIVIDENDS, //
                    AccountTransaction.Type.FEES, //
                    AccountTransaction.Type.FEES_REFUND, //
                    AccountTransaction.Type.TAXES, //
                    AccountTransaction.Type.TAX_REFUND);

    private static final Set<AccountTransaction.Type> OPTIONAL_SECURITY_ACCOUNT_TYPES = EnumSet.of( //
                    AccountTransaction.Type.FEES, //
                    AccountTransaction.Type.FEES_REFUND, //
                    AccountTransaction.Type.TAXES, //
                    AccountTransaction.Type.TAX_REFUND);

    private static final Set<String> ALL_CANONICAL_TYPES = Set.of( //
                    "DEPOSIT", "REMOVAL", "INTEREST", "INTEREST_CHARGE", "DIVIDENDS", //
                    "FEES", "FEES_REFUND", "TAXES", "TAX_REFUND", //
                    "BUY", "SELL", "DELIVERY_INBOUND", "DELIVERY_OUTBOUND", //
                    "TRANSFER", "SECURITY_TRANSFER");

    private static final Set<String> CREATE_FIELDS = Set.of( //
                    "type", "date", "amount", "targetAmount", "currencyCode", //
                    "cashAccount", "investmentAccount", //
                    "fromCashAccount", "toCashAccount", //
                    "fromInvestmentAccount", "toInvestmentAccount", //
                    "instrument", "shares", "fee", "tax", //
                    "forexAmount", "forexCurrency", "exDate", "note", "source");

    private static final Set<String> PATCH_FIELDS = Set.of( //
                    "type", "date", "amount", "targetAmount", //
                    "cashAccount", "investmentAccount", //
                    "fromCashAccount", "toCashAccount", //
                    "fromInvestmentAccount", "toInvestmentAccount", //
                    "instrument", "shares", "fee", "tax", //
                    "forexAmount", "forexCurrency", "exDate", "note", "source");

    private sealed interface Event
    {
        String uuid();

        String linkedUuid();

        String type();

        LocalDateTime dateTime();

        boolean touchesCashAccount(Account account);

        boolean touchesInvestmentAccount(Portfolio portfolio);

        boolean touchesInstrument(Security security);

        JsonObject toJson();
    }

    private record SimpleAccountEvent(Account account, AccountTransaction tx) implements Event
    {
        @Override
        public String uuid()
        {
            return tx.getUUID();
        }

        @Override
        public String linkedUuid()
        {
            return null;
        }

        @Override
        public String type()
        {
            return tx.getType().name();
        }

        @Override
        public LocalDateTime dateTime()
        {
            return tx.getDateTime();
        }

        @Override
        public boolean touchesCashAccount(Account candidate)
        {
            return account.equals(candidate);
        }

        @Override
        public boolean touchesInvestmentAccount(Portfolio candidate)
        {
            return false;
        }

        @Override
        public boolean touchesInstrument(Security candidate)
        {
            return candidate.equals(tx.getSecurity());
        }

        @Override
        public JsonObject toJson()
        {
            var json = baseJson(uuid(), null, type(), dateTime(), tx.getMonetaryAmount(), tx.getNote(), tx.getSource());
            json.add("cashAccount", EntityJson.reference(account));
            if (tx.getSecurity() != null)
                json.add("instrument", EntityJson.reference(tx.getSecurity()));
            if (tx.getShares() != 0)
                json.add("shares", EntityJson.decimal(tx.getShares(), Values.Share.precision()));
            if (tx.getExDate() != null)
                json.addProperty("exDate", tx.getExDate().toLocalDate().toString());
            addUnitsJson(json, tx);
            return json;
        }
    }

    private record BuySellEvent(BuySellEntry entry) implements Event
    {
        @Override
        public String uuid()
        {
            return entry.getPortfolioTransaction().getUUID();
        }

        @Override
        public String linkedUuid()
        {
            return entry.getAccountTransaction().getUUID();
        }

        @Override
        public String type()
        {
            return entry.getPortfolioTransaction().getType().name();
        }

        @Override
        public LocalDateTime dateTime()
        {
            return entry.getPortfolioTransaction().getDateTime();
        }

        @Override
        public boolean touchesCashAccount(Account candidate)
        {
            return candidate.equals(entry.getAccount());
        }

        @Override
        public boolean touchesInvestmentAccount(Portfolio candidate)
        {
            return candidate.equals(entry.getPortfolio());
        }

        @Override
        public boolean touchesInstrument(Security candidate)
        {
            return candidate.equals(entry.getPortfolioTransaction().getSecurity());
        }

        @Override
        public JsonObject toJson()
        {
            var ptx = entry.getPortfolioTransaction();
            var json = baseJson(uuid(), linkedUuid(), type(), dateTime(), ptx.getMonetaryAmount(), ptx.getNote(),
                            ptx.getSource());
            json.add("investmentAccount", EntityJson.reference(entry.getPortfolio()));
            json.add("cashAccount", EntityJson.reference(entry.getAccount()));
            if (ptx.getSecurity() != null)
                json.add("instrument", EntityJson.reference(ptx.getSecurity()));
            if (ptx.getShares() != 0)
                json.add("shares", EntityJson.decimal(ptx.getShares(), Values.Share.precision()));
            addUnitsJson(json, ptx);
            return json;
        }
    }

    private record DeliveryEvent(Portfolio portfolio, PortfolioTransaction tx) implements Event
    {
        @Override
        public String uuid()
        {
            return tx.getUUID();
        }

        @Override
        public String linkedUuid()
        {
            return null;
        }

        @Override
        public String type()
        {
            return tx.getType().name();
        }

        @Override
        public LocalDateTime dateTime()
        {
            return tx.getDateTime();
        }

        @Override
        public boolean touchesCashAccount(Account candidate)
        {
            return false;
        }

        @Override
        public boolean touchesInvestmentAccount(Portfolio candidate)
        {
            return portfolio.equals(candidate);
        }

        @Override
        public boolean touchesInstrument(Security candidate)
        {
            return candidate.equals(tx.getSecurity());
        }

        @Override
        public JsonObject toJson()
        {
            var json = baseJson(uuid(), null, type(), dateTime(), tx.getMonetaryAmount(), tx.getNote(), tx.getSource());
            json.add("investmentAccount", EntityJson.reference(portfolio));
            if (tx.getSecurity() != null)
                json.add("instrument", EntityJson.reference(tx.getSecurity()));
            if (tx.getShares() != 0)
                json.add("shares", EntityJson.decimal(tx.getShares(), Values.Share.precision()));
            addUnitsJson(json, tx);
            return json;
        }
    }

    private record AccountTransferEvent(AccountTransferEntry entry) implements Event
    {
        @Override
        public String uuid()
        {
            return entry.getSourceTransaction().getUUID();
        }

        @Override
        public String linkedUuid()
        {
            return entry.getTargetTransaction().getUUID();
        }

        @Override
        public String type()
        {
            return "TRANSFER";
        }

        @Override
        public LocalDateTime dateTime()
        {
            return entry.getSourceTransaction().getDateTime();
        }

        @Override
        public boolean touchesCashAccount(Account candidate)
        {
            return candidate.equals(entry.getSourceAccount()) || candidate.equals(entry.getTargetAccount());
        }

        @Override
        public boolean touchesInvestmentAccount(Portfolio candidate)
        {
            return false;
        }

        @Override
        public boolean touchesInstrument(Security candidate)
        {
            return false;
        }

        @Override
        public JsonObject toJson()
        {
            var src = entry.getSourceTransaction();
            var dst = entry.getTargetTransaction();
            var json = baseJson(uuid(), linkedUuid(), type(), dateTime(), src.getMonetaryAmount(), src.getNote(),
                            src.getSource());
            json.add("fromCashAccount", EntityJson.reference(entry.getSourceAccount()));
            json.add("toCashAccount", EntityJson.reference(entry.getTargetAccount()));
            json.add("targetAmount", EntityJson.toJson(dst.getMonetaryAmount()));
            src.getUnit(Unit.Type.GROSS_VALUE)
                            .ifPresent(unit -> json.add("exchangeRate", EntityJson.decimal(unit.getExchangeRate())));
            return json;
        }
    }

    private record PortfolioTransferEvent(PortfolioTransferEntry entry) implements Event
    {
        @Override
        public String uuid()
        {
            return entry.getSourceTransaction().getUUID();
        }

        @Override
        public String linkedUuid()
        {
            return entry.getTargetTransaction().getUUID();
        }

        @Override
        public String type()
        {
            return "SECURITY_TRANSFER";
        }

        @Override
        public LocalDateTime dateTime()
        {
            return entry.getSourceTransaction().getDateTime();
        }

        @Override
        public boolean touchesCashAccount(Account candidate)
        {
            return false;
        }

        @Override
        public boolean touchesInvestmentAccount(Portfolio candidate)
        {
            return candidate.equals(entry.getSourcePortfolio()) || candidate.equals(entry.getTargetPortfolio());
        }

        @Override
        public boolean touchesInstrument(Security candidate)
        {
            return candidate.equals(entry.getSourceTransaction().getSecurity());
        }

        @Override
        public JsonObject toJson()
        {
            var src = entry.getSourceTransaction();
            var json = baseJson(uuid(), linkedUuid(), type(), dateTime(), src.getMonetaryAmount(), src.getNote(),
                            src.getSource());
            json.add("fromInvestmentAccount", EntityJson.reference(entry.getSourcePortfolio()));
            json.add("toInvestmentAccount", EntityJson.reference(entry.getTargetPortfolio()));
            if (src.getSecurity() != null)
                json.add("instrument", EntityJson.reference(src.getSecurity()));
            if (src.getShares() != 0)
                json.add("shares", EntityJson.decimal(src.getShares(), Values.Share.precision()));
            return json;
        }
    }

    private TransactionsHandler()
    {
    }

    // ── read ────────────────────────────────────────────────────────────────

    public static JsonElement list(Client client, String cashAccountParam, String investmentAccountParam,
                    String instrumentParam, String typeParam, String fromParam, String toParam, String offsetParam,
                    String limitParam)
    {
        var errors = new ArrayList<ApiException.FieldError>();

        var cashAccount = resolveOptionalAccount(client, "cashAccount", cashAccountParam, errors);
        var investmentAccount = resolveOptionalPortfolio(client, "investmentAccount", investmentAccountParam, errors);
        var instrument = resolveOptionalSecurity(client, "instrument", instrumentParam, errors);
        var types = parseTypeFilter(typeParam, errors);
        var from = fromParam == null ? null : CalcParams.date("from", fromParam, errors);
        var to = toParam == null ? null : CalcParams.date("to", toParam, errors);
        if (from != null && to != null && from.isAfter(to))
            errors.add(new ApiException.FieldError("to", "invalid-range", "to must be on or after from"));

        var offset = parseNonNegativeInt("offset", offsetParam, 0, errors);
        var limit = limitParam == null ? null : parsePositiveInt("limit", limitParam, errors);

        if (!errors.isEmpty())
            throw ApiException.badRequest(errors);

        var matched = new ArrayList<Event>();
        for (var event : collectEvents(client))
        {
            if (cashAccount != null && !event.touchesCashAccount(cashAccount))
                continue;
            if (investmentAccount != null && !event.touchesInvestmentAccount(investmentAccount))
                continue;
            if (instrument != null && !event.touchesInstrument(instrument))
                continue;
            if (types != null && !types.contains(event.type()))
                continue;
            var date = event.dateTime().toLocalDate();
            if (from != null && date.isBefore(from))
                continue;
            if (to != null && date.isAfter(to))
                continue;
            matched.add(event);
        }

        matched.sort(Comparator.comparing(Event::dateTime).thenComparing(Event::uuid));

        var items = new JsonArray();
        var start = Math.min(offset, matched.size());
        var end = limit == null ? matched.size() : Math.min(matched.size(), start + limit);
        for (int i = start; i < end; i++)
            items.add(matched.get(i).toJson());

        var json = new JsonObject();
        json.addProperty("totalCount", matched.size());
        if (cashAccount != null)
        {
            var cutoff = to != null ? to.plusDays(1).atStartOfDay() : LocalDateTime.MAX;
            var balance = Money.of(cashAccount.getCurrencyCode(), cashAccount.getCurrentAmount(cutoff));
            json.add("cashBalance", EntityJson.toJson(balance));
        }
        json.add("items", items);
        return json;
    }

    public static JsonElement get(Client client, String uuid)
    {
        return findEvent(client, uuid).orElseThrow(ApiException::notFound).toJson();
    }

    // ── create ──────────────────────────────────────────────────────────────

    public static JsonElement create(Client client, JsonObject body)
    {
        var errors = new ArrayList<ApiException.FieldError>();

        for (var key : body.keySet())
        {
            if (!CREATE_FIELDS.contains(key))
                errors.add(new ApiException.FieldError(key, "unknown-field", "field is not supported"));
        }

        var typeName = requireText(body, "type", errors);
        if (typeName != null && !ALL_CANONICAL_TYPES.contains(typeName))
        {
            errors.add(new ApiException.FieldError("type", "invalid-value",
                            "type must be one of: " + String.join(", ", ALL_CANONICAL_TYPES.stream().sorted().toList())));
            typeName = null;
        }

        var dateTime = requireDateTime(body, "date", errors);
        var note = optionalTextOrNull(body, "note", errors);
        var source = optionalTextOrNull(body, "source", errors);

        if (typeName == null)
        {
            if (!body.has("amount") || body.get("amount").isJsonNull())
                errors.add(new ApiException.FieldError("amount", "required", "amount is required"));
            throw ApiException.validation(errors);
        }

        Event created = switch (typeName)
        {
            case "TRANSFER" -> createAccountTransfer(client, body, dateTime, note, source, errors);
            case "SECURITY_TRANSFER" -> createPortfolioTransfer(client, body, dateTime, note, source, errors);
            case "BUY", "SELL" -> createBuySell(client, body, PortfolioTransaction.Type.valueOf(typeName), dateTime,
                            note, source, errors);
            case "DELIVERY_INBOUND", "DELIVERY_OUTBOUND" -> createDelivery(client, body,
                            PortfolioTransaction.Type.valueOf(typeName), dateTime, note, source, errors);
            default -> createSimpleAccount(client, body, AccountTransaction.Type.valueOf(typeName), dateTime, note,
                            source, errors);
        };

        client.markDirty();
        return created.toJson();
    }

    private static Event createSimpleAccount(Client client, JsonObject body, AccountTransaction.Type type,
                    LocalDateTime dateTime, String note, String source, List<ApiException.FieldError> errors)
    {
        forbidFields(body, errors, "type " + type.name(), "investmentAccount", "fromCashAccount", "toCashAccount",
                        "targetAmount", "fromInvestmentAccount", "toInvestmentAccount", "currencyCode");

        var account = requireAccount(client, body, "cashAccount", errors);
        var amount = requirePositiveAmount(body, "amount", errors);
        var fee = optionalNonNegativeAmount(body, "fee", errors);
        var tax = optionalNonNegativeAmount(body, "tax", errors);
        var exDate = optionalDate(body, "exDate", errors);

        Security security = null;
        if (type == AccountTransaction.Type.DIVIDENDS)
        {
            security = requireSecurity(client, body, "instrument", errors);
        }
        else if (OPTIONAL_SECURITY_ACCOUNT_TYPES.contains(type))
        {
            security = optionalSecurity(client, body, "instrument", errors);
        }
        else
        {
            forbidFields(body, errors, "type " + type.name(), "instrument");
        }

        Long shares = null;
        if (type == AccountTransaction.Type.DIVIDENDS)
            shares = optionalNonNegativeShares(body, "shares", errors);
        else
            forbidFields(body, errors, "type " + type.name(), "shares");

        var txCurrency = account != null ? account.getCurrencyCode() : null;
        var forex = parseForexPair(body, txCurrency, errors);

        long feeVal = fee != null ? fee : 0L;
        long taxVal = tax != null ? tax : 0L;
        if (amount != null && type.isDebit() && feeVal + taxVal > amount)
            errors.add(new ApiException.FieldError("fee", "invalid-range",
                            "fee plus tax cannot exceed amount on a debit transaction"));

        Unit grossUnit = null;
        if (forex != null && amount != null && txCurrency != null)
        {
            long gross = type.isCredit() ? amount + feeVal + taxVal : amount - feeVal - taxVal;
            grossUnit = buildGrossValueUnit(txCurrency, gross, forex.currency(), forex.amount(), errors);
        }

        if (!errors.isEmpty())
            throw ApiException.validation(errors);

        var tx = new AccountTransaction();
        tx.setType(type);
        tx.setDateTime(dateTime);
        tx.setCurrencyCode(account.getCurrencyCode());
        tx.setAmount(amount);
        tx.setSecurity(security);
        if (shares != null)
            tx.setShares(shares);
        if (exDate != null)
            tx.setExDate(exDate.atStartOfDay());
        tx.setNote(note);
        tx.setSource(source);
        if (grossUnit != null)
            tx.addUnit(grossUnit);
        if (feeVal > 0)
            tx.addUnit(new Unit(Unit.Type.FEE, Money.of(account.getCurrencyCode(), feeVal)));
        if (taxVal > 0)
            tx.addUnit(new Unit(Unit.Type.TAX, Money.of(account.getCurrencyCode(), taxVal)));

        account.addTransaction(tx);
        return new SimpleAccountEvent(account, tx);
    }

    private static Event createBuySell(Client client, JsonObject body, PortfolioTransaction.Type type,
                    LocalDateTime dateTime, String note, String source, List<ApiException.FieldError> errors)
    {
        forbidFields(body, errors, "type " + type.name(), "fromCashAccount", "toCashAccount", "targetAmount",
                        "fromInvestmentAccount", "toInvestmentAccount", "currencyCode", "exDate");

        var account = requireAccount(client, body, "cashAccount", errors);
        var portfolio = requirePortfolio(client, body, "investmentAccount", errors);
        var security = requireSecurityWithCurrency(client, body, "instrument", errors);
        var amount = requirePositiveAmount(body, "amount", errors);
        var shares = requirePositiveShares(body, "shares", errors);
        var fee = optionalNonNegativeAmount(body, "fee", errors);
        var tax = optionalNonNegativeAmount(body, "tax", errors);

        var txCurrency = account != null ? account.getCurrencyCode() : null;
        var forex = parseForexPair(body, txCurrency, errors);

        long feeVal = fee != null ? fee : 0L;
        long taxVal = tax != null ? tax : 0L;
        if (amount != null && type.isPurchase() && feeVal + taxVal > amount)
            errors.add(new ApiException.FieldError("fee", "invalid-range",
                            "fee plus tax cannot exceed amount on a purchase"));

        Unit grossUnit = null;
        if (forex != null && amount != null && txCurrency != null)
        {
            long gross = type.isPurchase() ? amount - feeVal - taxVal : amount + feeVal + taxVal;
            grossUnit = buildGrossValueUnit(txCurrency, gross, forex.currency(), forex.amount(), errors);
        }

        if (!errors.isEmpty())
            throw ApiException.validation(errors);

        var entry = new BuySellEntry(portfolio, account);
        entry.setType(type);
        entry.setDate(dateTime);
        entry.setSecurity(security);
        entry.setShares(shares);
        entry.setCurrencyCode(account.getCurrencyCode());
        entry.setAmount(amount);
        entry.setNote(note);
        entry.setSource(source);

        // Fees, taxes and forex belong only on the portfolio transaction
        var ptx = entry.getPortfolioTransaction();
        if (grossUnit != null)
            ptx.addUnit(grossUnit);
        if (feeVal > 0)
            ptx.addUnit(new Unit(Unit.Type.FEE, Money.of(account.getCurrencyCode(), feeVal)));
        if (taxVal > 0)
            ptx.addUnit(new Unit(Unit.Type.TAX, Money.of(account.getCurrencyCode(), taxVal)));

        entry.insert();
        return new BuySellEvent(entry);
    }

    private static Event createDelivery(Client client, JsonObject body, PortfolioTransaction.Type type,
                    LocalDateTime dateTime, String note, String source, List<ApiException.FieldError> errors)
    {
        forbidFields(body, errors, "type " + type.name(), "cashAccount", "fromCashAccount", "toCashAccount",
                        "targetAmount", "fromInvestmentAccount", "toInvestmentAccount", "exDate");

        var portfolio = requirePortfolio(client, body, "investmentAccount", errors);
        var security = requireSecurityWithCurrency(client, body, "instrument", errors);
        var amount = requireNonNegativeAmount(body, "amount", errors);
        var shares = requirePositiveShares(body, "shares", errors);
        var fee = optionalNonNegativeAmount(body, "fee", errors);
        var tax = optionalNonNegativeAmount(body, "tax", errors);
        var explicitCurrency = optionalCurrency(body, "currencyCode", errors);

        var txCurrency = explicitCurrency != null ? explicitCurrency
                        : security != null ? security.getCurrencyCode() : null;
        var forex = parseForexPair(body, txCurrency, errors);

        long feeVal = fee != null ? fee : 0L;
        long taxVal = tax != null ? tax : 0L;
        if (amount != null && type.isPurchase() && feeVal + taxVal > amount)
            errors.add(new ApiException.FieldError("fee", "invalid-range",
                            "fee plus tax cannot exceed amount on an inbound delivery"));

        Unit grossUnit = null;
        if (forex != null && amount != null && txCurrency != null)
        {
            long gross = type.isPurchase() ? amount - feeVal - taxVal : amount + feeVal + taxVal;
            grossUnit = buildGrossValueUnit(txCurrency, gross, forex.currency(), forex.amount(), errors);
        }

        if (!errors.isEmpty())
            throw ApiException.validation(errors);

        var tx = new PortfolioTransaction();
        tx.setType(type);
        tx.setDateTime(dateTime);
        tx.setCurrencyCode(txCurrency);
        tx.setSecurity(security);
        tx.setShares(shares);
        tx.setAmount(amount);
        tx.setNote(note);
        tx.setSource(source);
        if (grossUnit != null)
            tx.addUnit(grossUnit);
        if (feeVal > 0)
            tx.addUnit(new Unit(Unit.Type.FEE, Money.of(txCurrency, feeVal)));
        if (taxVal > 0)
            tx.addUnit(new Unit(Unit.Type.TAX, Money.of(txCurrency, taxVal)));

        portfolio.addTransaction(tx);
        return new DeliveryEvent(portfolio, tx);
    }

    private static Event createAccountTransfer(Client client, JsonObject body, LocalDateTime dateTime, String note,
                    String source, List<ApiException.FieldError> errors)
    {
        forbidFields(body, errors, "type TRANSFER", "cashAccount", "investmentAccount", "fromInvestmentAccount",
                        "toInvestmentAccount", "instrument", "shares", "fee", "tax", "forexAmount", "forexCurrency",
                        "currencyCode", "exDate");

        var from = requireAccount(client, body, "fromCashAccount", errors);
        var to = requireAccount(client, body, "toCashAccount", errors);
        if (from != null && from.equals(to))
            errors.add(new ApiException.FieldError("toCashAccount", "invalid-value",
                            "fromCashAccount and toCashAccount must be different"));

        var sourceAmount = requirePositiveAmount(body, "amount", errors);
        Long targetAmount = null;
        if (body.has("targetAmount") && !body.get("targetAmount").isJsonNull())
            targetAmount = requirePositiveAmount(body, "targetAmount", errors);

        var sameCurrency = from != null && to != null && from.getCurrencyCode().equals(to.getCurrencyCode());
        Unit forexUnit = null;
        if (from != null && to != null)
        {
            if (sameCurrency)
            {
                if (targetAmount != null && sourceAmount != null && !targetAmount.equals(sourceAmount))
                    errors.add(new ApiException.FieldError("targetAmount", "invalid-value",
                                    "targetAmount must equal amount for a same-currency transfer"));
                targetAmount = sourceAmount;
            }
            else
            {
                if (targetAmount == null && !hasErrorFor(errors, "targetAmount"))
                    errors.add(new ApiException.FieldError("targetAmount", "required",
                                    "targetAmount is required for a cross-currency transfer"));
                else if (sourceAmount != null && targetAmount != null)
                    forexUnit = buildGrossValueUnit(from.getCurrencyCode(), sourceAmount, to.getCurrencyCode(),
                                    targetAmount, errors);
            }
        }

        if (!errors.isEmpty())
            throw ApiException.validation(errors);

        var entry = new AccountTransferEntry(from, to);
        entry.setDate(dateTime);
        entry.setNote(note);
        entry.setSource(source);

        var src = entry.getSourceTransaction();
        var dst = entry.getTargetTransaction();
        src.setCurrencyCode(from.getCurrencyCode());
        dst.setCurrencyCode(to.getCurrencyCode());
        src.setAmount(sourceAmount);
        dst.setAmount(targetAmount);
        if (forexUnit != null)
            src.addUnit(forexUnit);

        entry.insert();
        return new AccountTransferEvent(entry);
    }

    private static Event createPortfolioTransfer(Client client, JsonObject body, LocalDateTime dateTime, String note,
                    String source, List<ApiException.FieldError> errors)
    {
        forbidFields(body, errors, "type SECURITY_TRANSFER", "cashAccount", "investmentAccount", "fromCashAccount",
                        "toCashAccount", "targetAmount", "fee", "tax", "forexAmount", "forexCurrency", "exDate");

        var from = requirePortfolio(client, body, "fromInvestmentAccount", errors);
        var to = requirePortfolio(client, body, "toInvestmentAccount", errors);
        if (from != null && from.equals(to))
            errors.add(new ApiException.FieldError("toInvestmentAccount", "invalid-value",
                            "fromInvestmentAccount and toInvestmentAccount must be different"));

        var security = requireSecurityWithCurrency(client, body, "instrument", errors);
        var shares = requirePositiveShares(body, "shares", errors);
        var amount = requireNonNegativeAmount(body, "amount", errors);
        var explicitCurrency = optionalCurrency(body, "currencyCode", errors);
        var txCurrency = explicitCurrency != null ? explicitCurrency
                        : security != null ? security.getCurrencyCode() : null;

        if (!errors.isEmpty())
            throw ApiException.validation(errors);

        var entry = new PortfolioTransferEntry(from, to);
        entry.setDate(dateTime);
        entry.setSecurity(security);
        entry.setShares(shares);
        entry.setAmount(amount);
        entry.setCurrencyCode(txCurrency);
        entry.setNote(note);
        entry.setSource(source);
        entry.insert();
        return new PortfolioTransferEvent(entry);
    }

    // ── patch ───────────────────────────────────────────────────────────────

    public static JsonElement patch(Client client, String uuid, JsonObject body)
    {
        var event = findEvent(client, uuid).orElseThrow(ApiException::notFound);

        var errors = new ArrayList<ApiException.FieldError>();
        for (var key : body.keySet())
        {
            if (!PATCH_FIELDS.contains(key))
                errors.add(new ApiException.FieldError(key, "unknown-field", "field is not writable"));
        }

        if (body.isEmpty())
            return event.toJson();

        Event updated = switch (event)
        {
            case SimpleAccountEvent e -> patchSimpleAccount(client, e, body, errors);
            case BuySellEvent e -> patchBuySell(client, e, body, errors);
            case DeliveryEvent e -> patchDelivery(client, e, body, errors);
            case AccountTransferEvent e -> patchAccountTransfer(client, e, body, errors);
            case PortfolioTransferEvent e -> patchPortfolioTransfer(client, e, body, errors);
        };

        client.markDirty();
        return updated.toJson();
    }

    private static Event patchSimpleAccount(Client client, SimpleAccountEvent event, JsonObject body,
                    List<ApiException.FieldError> errors)
    {
        forbidFields(body, errors, "account transaction", "investmentAccount", "fromCashAccount", "toCashAccount",
                        "targetAmount", "fromInvestmentAccount", "toInvestmentAccount");

        var tx = event.tx();
        var newType = tx.getType();
        if (body.has("type"))
        {
            var typeStr = requireText(body, "type", errors);
            if (typeStr != null)
            {
                try
                {
                    var candidate = AccountTransaction.Type.valueOf(typeStr);
                    if (!SIMPLE_ACCOUNT_TYPES.contains(candidate))
                        errors.add(new ApiException.FieldError("type", "invalid-value",
                                        "cannot change a simple account transaction to " + typeStr));
                    else
                        newType = candidate;
                }
                catch (IllegalArgumentException e)
                {
                    errors.add(new ApiException.FieldError("type", "invalid-value",
                                    "cannot change a simple account transaction to " + typeStr));
                }
            }
        }

        var newDate = body.has("date") ? requireDateTime(body, "date", errors) : tx.getDateTime();
        Long newAmount = body.has("amount") ? requirePositiveAmount(body, "amount", errors) : Long.valueOf(tx.getAmount());

        var newAccount = event.account();
        if (body.has("cashAccount"))
        {
            var candidate = requireAccount(client, body, "cashAccount", errors);
            if (candidate != null && !candidate.getCurrencyCode().equals(tx.getCurrencyCode()))
                errors.add(new ApiException.FieldError("cashAccount", "invalid-value",
                                "cashAccount currency (" + candidate.getCurrencyCode()
                                                + ") must match transaction currency (" + tx.getCurrencyCode() + ")"));
            else if (candidate != null)
                newAccount = candidate;
        }

        var newSecurity = tx.getSecurity();
        if (body.has("instrument"))
            newSecurity = optionalSecurity(client, body, "instrument", errors);

        if (newType == AccountTransaction.Type.DIVIDENDS && newSecurity == null && !hasErrorFor(errors, "instrument"))
            errors.add(new ApiException.FieldError("instrument", "required",
                            "instrument is required for DIVIDENDS transactions"));
        if (!OPTIONAL_SECURITY_ACCOUNT_TYPES.contains(newType) && newType != AccountTransaction.Type.DIVIDENDS
                        && newSecurity != null)
            errors.add(new ApiException.FieldError("instrument", "invalid-value",
                            "instrument is not allowed on " + newType.name() + " transactions"));

        var newShares = tx.getShares();
        if (body.has("shares"))
        {
            if (body.get("shares").isJsonNull())
                newShares = 0L;
            else
            {
                var parsed = optionalNonNegativeShares(body, "shares", errors);
                if (parsed != null)
                    newShares = parsed;
            }
        }
        if (newType != AccountTransaction.Type.DIVIDENDS && newShares != 0L)
            errors.add(new ApiException.FieldError("shares", "invalid-value",
                            "shares are only allowed on DIVIDENDS transactions"));

        var newExDate = tx.getExDate();
        if (body.has("exDate"))
        {
            if (body.get("exDate").isJsonNull())
                newExDate = null;
            else
            {
                var parsed = optionalDate(body, "exDate", errors);
                if (parsed != null)
                    newExDate = parsed.atStartOfDay();
            }
        }

        var newNote = body.has("note") ? optionalTextOrNull(body, "note", errors) : tx.getNote();
        var newSource = body.has("source") ? optionalTextOrNull(body, "source", errors) : tx.getSource();

        var units = planUnitsPatch(tx, body, newAmount, newType.isDebit(), errors);

        if (!errors.isEmpty())
            throw ApiException.validation(errors);

        if (!newAccount.equals(event.account()))
        {
            event.account().getTransactions().remove(tx);
            newAccount.addTransaction(tx);
        }

        tx.setType(newType);
        tx.setDateTime(newDate);
        tx.setAmount(newAmount);
        tx.setSecurity(newSecurity);
        tx.setShares(newShares);
        tx.setExDate(newExDate);
        tx.setNote(newNote);
        tx.setSource(newSource);
        applyUnitsPatch(tx, units);
        return new SimpleAccountEvent(newAccount, tx);
    }

    private static Event patchBuySell(Client client, BuySellEvent event, JsonObject body,
                    List<ApiException.FieldError> errors)
    {
        forbidFields(body, errors, "BUY/SELL transaction", "fromCashAccount", "toCashAccount", "targetAmount",
                        "fromInvestmentAccount", "toInvestmentAccount", "exDate");

        var entry = event.entry();
        var ptx = entry.getPortfolioTransaction();
        var atx = entry.getAccountTransaction();

        var newType = ptx.getType();
        if (body.has("type"))
        {
            var typeStr = requireText(body, "type", errors);
            if ("BUY".equals(typeStr) || "SELL".equals(typeStr))
                newType = PortfolioTransaction.Type.valueOf(typeStr);
            else if (typeStr != null)
                errors.add(new ApiException.FieldError("type", "invalid-value",
                                "BUY/SELL transaction type can only be changed between BUY and SELL"));
        }

        var newDate = body.has("date") ? requireDateTime(body, "date", errors) : ptx.getDateTime();
        Long newAmount = body.has("amount") ? requirePositiveAmount(body, "amount", errors) : Long.valueOf(ptx.getAmount());
        Long newShares = body.has("shares") ? requirePositiveShares(body, "shares", errors) : Long.valueOf(ptx.getShares());
        var newSecurity = body.has("instrument") ? requireSecurityWithCurrency(client, body, "instrument", errors)
                        : ptx.getSecurity();

        var newAccount = entry.getAccount();
        if (body.has("cashAccount"))
        {
            var candidate = requireAccount(client, body, "cashAccount", errors);
            if (candidate != null && !candidate.getCurrencyCode().equals(atx.getCurrencyCode()))
                errors.add(new ApiException.FieldError("cashAccount", "invalid-value",
                                "cashAccount currency (" + candidate.getCurrencyCode()
                                                + ") must match transaction currency (" + atx.getCurrencyCode() + ")"));
            else if (candidate != null)
                newAccount = candidate;
        }

        var newPortfolio = entry.getPortfolio();
        if (body.has("investmentAccount"))
        {
            var candidate = requirePortfolio(client, body, "investmentAccount", errors);
            if (candidate != null)
                newPortfolio = candidate;
        }

        var newNote = body.has("note") ? optionalTextOrNull(body, "note", errors) : ptx.getNote();
        var newSource = body.has("source") ? optionalTextOrNull(body, "source", errors) : ptx.getSource();

        var units = planUnitsPatch(ptx, body, newAmount, newType.isPurchase(), errors);

        if (!errors.isEmpty())
            throw ApiException.validation(errors);

        if (!newAccount.equals(entry.getAccount()))
        {
            entry.getAccount().getTransactions().remove(atx);
            entry.setAccount(newAccount);
            newAccount.addTransaction(atx);
        }

        if (!newPortfolio.equals(entry.getPortfolio()))
        {
            entry.getPortfolio().getTransactions().remove(ptx);
            entry.setPortfolio(newPortfolio);
            newPortfolio.addTransaction(ptx);
        }

        entry.setType(newType);
        entry.setDate(newDate);
        entry.setAmount(newAmount);
        entry.setShares(newShares);
        entry.setSecurity(newSecurity);
        entry.setNote(newNote);
        entry.setSource(newSource);
        applyUnitsPatch(ptx, units);
        return event;
    }

    private static Event patchDelivery(Client client, DeliveryEvent event, JsonObject body,
                    List<ApiException.FieldError> errors)
    {
        forbidFields(body, errors, "delivery transaction", "cashAccount", "fromCashAccount", "toCashAccount",
                        "targetAmount", "fromInvestmentAccount", "toInvestmentAccount", "exDate");

        var tx = event.tx();
        var newType = tx.getType();
        if (body.has("type"))
        {
            var typeStr = requireText(body, "type", errors);
            if ("DELIVERY_INBOUND".equals(typeStr) || "DELIVERY_OUTBOUND".equals(typeStr))
                newType = PortfolioTransaction.Type.valueOf(typeStr);
            else if (typeStr != null)
                errors.add(new ApiException.FieldError("type", "invalid-value",
                                "delivery type can only be changed between DELIVERY_INBOUND and DELIVERY_OUTBOUND"));
        }

        var newDate = body.has("date") ? requireDateTime(body, "date", errors) : tx.getDateTime();
        Long newAmount = body.has("amount") ? requireNonNegativeAmount(body, "amount", errors) : Long.valueOf(tx.getAmount());
        Long newShares = body.has("shares") ? requirePositiveShares(body, "shares", errors) : Long.valueOf(tx.getShares());
        var newSecurity = body.has("instrument") ? requireSecurityWithCurrency(client, body, "instrument", errors)
                        : tx.getSecurity();

        var newPortfolio = event.portfolio();
        if (body.has("investmentAccount"))
        {
            var candidate = requirePortfolio(client, body, "investmentAccount", errors);
            if (candidate != null)
                newPortfolio = candidate;
        }

        var newNote = body.has("note") ? optionalTextOrNull(body, "note", errors) : tx.getNote();
        var newSource = body.has("source") ? optionalTextOrNull(body, "source", errors) : tx.getSource();
        var units = planUnitsPatch(tx, body, newAmount, newType.isPurchase(), errors);

        if (!errors.isEmpty())
            throw ApiException.validation(errors);

        if (!newPortfolio.equals(event.portfolio()))
        {
            event.portfolio().getTransactions().remove(tx);
            newPortfolio.addTransaction(tx);
        }

        tx.setType(newType);
        tx.setDateTime(newDate);
        tx.setAmount(newAmount);
        tx.setShares(newShares);
        tx.setSecurity(newSecurity);
        tx.setNote(newNote);
        tx.setSource(newSource);
        applyUnitsPatch(tx, units);
        return new DeliveryEvent(newPortfolio, tx);
    }

    private static Event patchAccountTransfer(Client client, AccountTransferEvent event, JsonObject body,
                    List<ApiException.FieldError> errors)
    {
        forbidFields(body, errors, "TRANSFER transaction", "type", "cashAccount", "investmentAccount",
                        "fromInvestmentAccount", "toInvestmentAccount", "instrument", "shares", "fee", "tax",
                        "forexAmount", "forexCurrency", "exDate");

        var entry = event.entry();
        var src = entry.getSourceTransaction();
        var dst = entry.getTargetTransaction();

        var newDate = body.has("date") ? requireDateTime(body, "date", errors) : src.getDateTime();
        var newNote = body.has("note") ? optionalTextOrNull(body, "note", errors) : src.getNote();
        var newSource = body.has("source") ? optionalTextOrNull(body, "source", errors) : src.getSource();

        var newFrom = entry.getSourceAccount();
        if (body.has("fromCashAccount"))
        {
            var candidate = requireAccount(client, body, "fromCashAccount", errors);
            if (candidate != null && !candidate.getCurrencyCode().equals(src.getCurrencyCode()))
                errors.add(new ApiException.FieldError("fromCashAccount", "invalid-value",
                                "fromCashAccount currency must match source transaction currency"));
            else if (candidate != null)
                newFrom = candidate;
        }

        var newTo = entry.getTargetAccount();
        if (body.has("toCashAccount"))
        {
            var candidate = requireAccount(client, body, "toCashAccount", errors);
            if (candidate != null && !candidate.getCurrencyCode().equals(dst.getCurrencyCode()))
                errors.add(new ApiException.FieldError("toCashAccount", "invalid-value",
                                "toCashAccount currency must match target transaction currency"));
            else if (candidate != null)
                newTo = candidate;
        }

        if (newFrom.equals(newTo))
            errors.add(new ApiException.FieldError("toCashAccount", "invalid-value",
                            "fromCashAccount and toCashAccount must be different"));

        var sameCurrency = newFrom.getCurrencyCode().equals(newTo.getCurrencyCode());
        Long newSourceAmount = body.has("amount") ? requirePositiveAmount(body, "amount", errors)
                        : Long.valueOf(src.getAmount());
        Long newTargetAmount = body.has("targetAmount") ? requirePositiveAmount(body, "targetAmount", errors)
                        : Long.valueOf(dst.getAmount());

        Unit forexUnit = null;
        if (sameCurrency)
        {
            if (body.has("amount") && body.has("targetAmount") && newSourceAmount != null && newTargetAmount != null
                            && !newSourceAmount.equals(newTargetAmount))
                errors.add(new ApiException.FieldError("targetAmount", "invalid-value",
                                "targetAmount must equal amount for a same-currency transfer"));
            else if (body.has("amount"))
                newTargetAmount = newSourceAmount;
            else if (body.has("targetAmount"))
                newSourceAmount = newTargetAmount;
        }
        else if (newSourceAmount != null && newTargetAmount != null)
        {
            forexUnit = buildGrossValueUnit(newFrom.getCurrencyCode(), newSourceAmount, newTo.getCurrencyCode(),
                            newTargetAmount, errors);
        }

        if (!errors.isEmpty())
            throw ApiException.validation(errors);

        if (!newFrom.equals(entry.getSourceAccount()))
        {
            entry.getSourceAccount().getTransactions().remove(src);
            entry.setSourceAccount(newFrom);
            newFrom.addTransaction(src);
        }
        if (!newTo.equals(entry.getTargetAccount()))
        {
            entry.getTargetAccount().getTransactions().remove(dst);
            entry.setTargetAccount(newTo);
            newTo.addTransaction(dst);
        }

        entry.setDate(newDate);
        entry.setNote(newNote);
        entry.setSource(newSource);
        src.setAmount(newSourceAmount);
        dst.setAmount(newTargetAmount);
        src.clearUnits();
        if (forexUnit != null)
            src.addUnit(forexUnit);

        return event;
    }

    private static Event patchPortfolioTransfer(Client client, PortfolioTransferEvent event, JsonObject body,
                    List<ApiException.FieldError> errors)
    {
        forbidFields(body, errors, "SECURITY_TRANSFER transaction", "type", "cashAccount", "investmentAccount",
                        "fromCashAccount", "toCashAccount", "targetAmount", "fee", "tax", "forexAmount",
                        "forexCurrency", "exDate");

        var entry = event.entry();
        var src = entry.getSourceTransaction();
        var dst = entry.getTargetTransaction();

        var newDate = body.has("date") ? requireDateTime(body, "date", errors) : src.getDateTime();
        Long newAmount = body.has("amount") ? requireNonNegativeAmount(body, "amount", errors)
                        : Long.valueOf(src.getAmount());
        Long newShares = body.has("shares") ? requirePositiveShares(body, "shares", errors)
                        : Long.valueOf(src.getShares());
        var newSecurity = body.has("instrument") ? requireSecurityWithCurrency(client, body, "instrument", errors)
                        : src.getSecurity();
        var newNote = body.has("note") ? optionalTextOrNull(body, "note", errors) : src.getNote();
        var newSource = body.has("source") ? optionalTextOrNull(body, "source", errors) : src.getSource();

        var newFrom = entry.getSourcePortfolio();
        if (body.has("fromInvestmentAccount"))
        {
            var candidate = requirePortfolio(client, body, "fromInvestmentAccount", errors);
            if (candidate != null)
                newFrom = candidate;
        }

        var newTo = entry.getTargetPortfolio();
        if (body.has("toInvestmentAccount"))
        {
            var candidate = requirePortfolio(client, body, "toInvestmentAccount", errors);
            if (candidate != null)
                newTo = candidate;
        }

        if (newFrom.equals(newTo))
            errors.add(new ApiException.FieldError("toInvestmentAccount", "invalid-value",
                            "fromInvestmentAccount and toInvestmentAccount must be different"));

        if (!errors.isEmpty())
            throw ApiException.validation(errors);

        if (!newFrom.equals(entry.getSourcePortfolio()))
        {
            entry.getSourcePortfolio().getTransactions().remove(src);
            entry.setSourcePortfolio(newFrom);
            newFrom.addTransaction(src);
        }
        if (!newTo.equals(entry.getTargetPortfolio()))
        {
            entry.getTargetPortfolio().getTransactions().remove(dst);
            entry.setTargetPortfolio(newTo);
            newTo.addTransaction(dst);
        }

        entry.setDate(newDate);
        entry.setAmount(newAmount);
        entry.setShares(newShares);
        entry.setSecurity(newSecurity);
        entry.setNote(newNote);
        entry.setSource(newSource);
        return event;
    }

    // ── delete ──────────────────────────────────────────────────────────────

    public static void delete(Client client, String uuid)
    {
        var pair = findTransactionPair(client, uuid).orElseThrow(ApiException::notFound);
        pair.deleteTransaction(client);
        client.markDirty();
    }

    // ── units planning (atomic validate-then-apply) ─────────────────────────

    private record UnitsPlan(boolean changed, List<Unit> units)
    {
    }

    private record ForexInput(long amount, String currency)
    {
    }

    private static UnitsPlan planUnitsPatch(Transaction tx, JsonObject body, Long newAmount, boolean feesReduceGross,
                    List<ApiException.FieldError> errors)
    {
        var feeSpecified = body.has("fee");
        var taxSpecified = body.has("tax");
        var forexSpecified = body.has("forexAmount") || body.has("forexCurrency");
        var existingGrossUnit = tx.getUnit(Unit.Type.GROSS_VALUE);
        var amountChanged = body.has("amount") && newAmount != null && newAmount != tx.getAmount();

        if (!feeSpecified && !taxSpecified && !forexSpecified && !amountChanged)
            return new UnitsPlan(false, List.of());

        long newFeeSum = tx.getUnitSum(Unit.Type.FEE).getAmount();
        if (feeSpecified)
        {
            var parsed = optionalNonNegativeAmount(body, "fee", errors);
            newFeeSum = parsed != null ? parsed : 0L;
        }

        long newTaxSum = tx.getUnitSum(Unit.Type.TAX).getAmount();
        if (taxSpecified)
        {
            var parsed = optionalNonNegativeAmount(body, "tax", errors);
            newTaxSum = parsed != null ? parsed : 0L;
        }

        if (newAmount != null && feesReduceGross && newFeeSum + newTaxSum > newAmount)
            errors.add(new ApiException.FieldError("fee", "invalid-range",
                            "fee plus tax cannot exceed amount on this transaction"));

        ForexInput effectiveForex = null;
        if (forexSpecified)
        {
            var bothNull = (!body.has("forexAmount") || body.get("forexAmount").isJsonNull())
                            && (!body.has("forexCurrency") || body.get("forexCurrency").isJsonNull());
            if (!bothNull)
                effectiveForex = parseForexPair(body, tx.getCurrencyCode(), errors);
        }
        else if (existingGrossUnit.isPresent())
        {
            var existingForex = existingGrossUnit.get().getForex();
            effectiveForex = new ForexInput(existingForex.getAmount(), existingForex.getCurrencyCode());
        }

        // if nothing unit-related actually changed (e.g. amount changed on a
        // non-forex transaction with no fee/tax edit), leave units untouched
        if (!feeSpecified && !taxSpecified && !forexSpecified && effectiveForex == null)
            return new UnitsPlan(false, List.of());

        var planned = new ArrayList<Unit>();
        if (effectiveForex != null && newAmount != null)
        {
            long newGross = feesReduceGross ? newAmount - newFeeSum - newTaxSum : newAmount + newFeeSum + newTaxSum;
            var unit = buildGrossValueUnit(tx.getCurrencyCode(), newGross, effectiveForex.currency(),
                            effectiveForex.amount(), errors);
            if (unit != null)
                planned.add(unit);
        }

        if (feeSpecified)
        {
            if (newFeeSum > 0)
                planned.add(new Unit(Unit.Type.FEE, Money.of(tx.getCurrencyCode(), newFeeSum)));
        }
        else
        {
            tx.getUnits().filter(u -> u.getType() == Unit.Type.FEE).forEach(planned::add);
        }

        if (taxSpecified)
        {
            if (newTaxSum > 0)
                planned.add(new Unit(Unit.Type.TAX, Money.of(tx.getCurrencyCode(), newTaxSum)));
        }
        else
        {
            tx.getUnits().filter(u -> u.getType() == Unit.Type.TAX).forEach(planned::add);
        }

        return new UnitsPlan(true, planned);
    }

    private static void applyUnitsPatch(Transaction tx, UnitsPlan plan)
    {
        if (!plan.changed())
            return;
        tx.clearUnits();
        plan.units().forEach(tx::addUnit);
    }

    private static ForexInput parseForexPair(JsonObject body, String txCurrency, List<ApiException.FieldError> errors)
    {
        var hasAmount = body.has("forexAmount") && !body.get("forexAmount").isJsonNull();
        var hasCurrency = body.has("forexCurrency") && !body.get("forexCurrency").isJsonNull();

        if (!hasAmount && !hasCurrency)
            return null;

        if (!hasAmount)
            errors.add(new ApiException.FieldError("forexAmount", "required",
                            "forexAmount is required when forexCurrency is set"));
        if (!hasCurrency)
            errors.add(new ApiException.FieldError("forexCurrency", "required",
                            "forexCurrency is required when forexAmount is set"));

        Long amount = hasAmount ? requirePositiveAmount(body, "forexAmount", errors) : null;
        String currency = hasCurrency ? optionalCurrency(body, "forexCurrency", errors) : null;

        if (currency != null && currency.equals(txCurrency))
            errors.add(new ApiException.FieldError("forexCurrency", "invalid-value",
                            "forexCurrency must differ from transaction currency (" + txCurrency + ")"));

        if (amount == null || currency == null || currency.equals(txCurrency))
            return null;

        return new ForexInput(amount, currency);
    }

    private static Unit buildGrossValueUnit(String txCurrency, long grossAmount, String forexCurrency, long forexAmount,
                    List<ApiException.FieldError> errors)
    {
        if (grossAmount <= 0)
        {
            errors.add(new ApiException.FieldError("amount", "invalid-range",
                            "gross value after fees and taxes must be positive when forex is present"));
            return null;
        }

        var rate = BigDecimal.valueOf(grossAmount).divide(BigDecimal.valueOf(forexAmount), 10, RoundingMode.HALF_UP);
        try
        {
            return new Unit(Unit.Type.GROSS_VALUE, Money.of(txCurrency, grossAmount),
                            Money.of(forexCurrency, forexAmount), rate);
        }
        catch (IllegalArgumentException e)
        {
            errors.add(new ApiException.FieldError("forexAmount", "invalid-value", e.getMessage()));
            return null;
        }
    }

    // ── lookup & collection ─────────────────────────────────────────────────

    private static List<Event> collectEvents(Client client)
    {
        var events = new ArrayList<Event>();

        for (var account : client.getAccounts())
        {
            for (var tx : account.getTransactions())
            {
                CrossEntry ce = tx.getCrossEntry();
                if (ce == null)
                    events.add(new SimpleAccountEvent(account, tx));
                else if (ce instanceof AccountTransferEntry ate && tx == ate.getSourceTransaction())
                    events.add(new AccountTransferEvent(ate));
            }
        }

        for (var portfolio : client.getPortfolios())
        {
            for (var tx : portfolio.getTransactions())
            {
                CrossEntry ce = tx.getCrossEntry();
                if (ce == null)
                    events.add(new DeliveryEvent(portfolio, tx));
                else if (ce instanceof BuySellEntry bse)
                    events.add(new BuySellEvent(bse));
                else if (ce instanceof PortfolioTransferEntry pte && tx == pte.getSourceTransaction())
                    events.add(new PortfolioTransferEvent(pte));
            }
        }

        return events;
    }

    private static Optional<Event> findEvent(Client client, String uuid)
    {
        for (var event : collectEvents(client))
        {
            if (event.uuid().equals(uuid) || Objects.equals(event.linkedUuid(), uuid))
                return Optional.of(event);
        }
        return Optional.empty();
    }

    private static Optional<TransactionPair<?>> findTransactionPair(Client client, String uuid)
    {
        for (var account : client.getAccounts())
        {
            for (var tx : account.getTransactions())
            {
                if (tx.getUUID().equals(uuid))
                    return Optional.of(new TransactionPair<>(account, tx));
            }
        }

        for (var portfolio : client.getPortfolios())
        {
            for (var tx : portfolio.getTransactions())
            {
                if (tx.getUUID().equals(uuid))
                    return Optional.of(new TransactionPair<>(portfolio, tx));
            }
        }

        return Optional.empty();
    }

    // ── serialization helpers ───────────────────────────────────────────────

    private static JsonObject baseJson(String uuid, String linkedUuid, String type, LocalDateTime dateTime,
                    Money amount, String note, String source)
    {
        var json = new JsonObject();
        json.addProperty("uuid", uuid);
        if (linkedUuid != null)
            json.addProperty("linkedUuid", linkedUuid);
        json.addProperty("type", type);
        json.addProperty("date", EntityJson.DATE_TIME.format(dateTime));
        json.add("amount", EntityJson.toJson(amount));
        if (note != null && !note.isEmpty())
            json.addProperty("note", note);
        if (source != null && !source.isEmpty())
            json.addProperty("source", source);
        return json;
    }

    private static void addUnitsJson(JsonObject json, Transaction tx)
    {
        var fees = tx.getUnitSum(Unit.Type.FEE);
        if (!fees.isZero())
            json.add("fees", EntityJson.toJson(fees));

        var taxes = tx.getUnitSum(Unit.Type.TAX);
        if (!taxes.isZero())
            json.add("taxes", EntityJson.toJson(taxes));

        tx.getUnit(Unit.Type.GROSS_VALUE).ifPresent(unit -> {
            var forex = new JsonObject();
            forex.add("amount", EntityJson.toJson(unit.getForex()));
            forex.add("exchangeRate", EntityJson.decimal(unit.getExchangeRate()));
            json.add("forex", forex);
        });
    }

    // ── query-parameter parsers ─────────────────────────────────────────────

    private static Account resolveOptionalAccount(Client client, String field, String uuid,
                    List<ApiException.FieldError> errors)
    {
        if (uuid == null)
            return null;
        return client.getAccounts().stream().filter(a -> a.getUUID().equals(uuid)).findFirst().orElseGet(() -> {
            errors.add(new ApiException.FieldError(field, "unknown-entity", "no cash account with uuid " + uuid));
            return null;
        });
    }

    private static Portfolio resolveOptionalPortfolio(Client client, String field, String uuid,
                    List<ApiException.FieldError> errors)
    {
        if (uuid == null)
            return null;
        return client.getPortfolios().stream().filter(p -> p.getUUID().equals(uuid)).findFirst().orElseGet(() -> {
            errors.add(new ApiException.FieldError(field, "unknown-entity",
                            "no investment account with uuid " + uuid));
            return null;
        });
    }

    private static Security resolveOptionalSecurity(Client client, String field, String uuid,
                    List<ApiException.FieldError> errors)
    {
        if (uuid == null)
            return null;
        return client.getSecurities().stream().filter(s -> s.getUUID().equals(uuid)).findFirst().orElseGet(() -> {
            errors.add(new ApiException.FieldError(field, "unknown-entity", "no instrument with uuid " + uuid));
            return null;
        });
    }

    private static Set<String> parseTypeFilter(String param, List<ApiException.FieldError> errors)
    {
        if (param == null)
            return null;
        var result = new LinkedHashSet<String>();
        for (var token : param.split(",", -1))
        {
            var trimmed = token.trim();
            if (!ALL_CANONICAL_TYPES.contains(trimmed))
                errors.add(new ApiException.FieldError("type", "invalid-value", "unknown transaction type: " + trimmed));
            else
                result.add(trimmed);
        }
        return result;
    }

    private static int parseNonNegativeInt(String field, String value, int defaultValue,
                    List<ApiException.FieldError> errors)
    {
        if (value == null)
            return defaultValue;
        try
        {
            var parsed = Integer.parseInt(value);
            if (parsed < 0)
            {
                errors.add(new ApiException.FieldError(field, "invalid-range", field + " must be non-negative"));
                return defaultValue;
            }
            return parsed;
        }
        catch (NumberFormatException e)
        {
            errors.add(new ApiException.FieldError(field, "invalid-value", field + " must be an integer"));
            return defaultValue;
        }
    }

    private static Integer parsePositiveInt(String field, String value, List<ApiException.FieldError> errors)
    {
        try
        {
            var parsed = Integer.parseInt(value);
            if (parsed < 1)
            {
                errors.add(new ApiException.FieldError(field, "invalid-range", field + " must be at least 1"));
                return null;
            }
            return parsed;
        }
        catch (NumberFormatException e)
        {
            errors.add(new ApiException.FieldError(field, "invalid-value", field + " must be an integer"));
            return null;
        }
    }

    // ── body-field parsers & validators ─────────────────────────────────────

    private static void forbidFields(JsonObject body, List<ApiException.FieldError> errors, String context,
                    String... fields)
    {
        for (var field : fields)
        {
            if (body.has(field) && !body.get(field).isJsonNull())
                errors.add(new ApiException.FieldError(field, "invalid-value",
                                field + " is not applicable to " + context));
        }
    }

    private static boolean hasErrorFor(List<ApiException.FieldError> errors, String field)
    {
        return errors.stream().anyMatch(e -> field.equals(e.field()));
    }

    private static String requireText(JsonObject body, String field, List<ApiException.FieldError> errors)
    {
        var el = body.get(field);
        if (el == null || el.isJsonNull())
        {
            errors.add(new ApiException.FieldError(field, "required", field + " is required"));
            return null;
        }
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString())
        {
            errors.add(new ApiException.FieldError(field, "invalid-type", field + " must be a string"));
            return null;
        }
        var value = el.getAsString();
        if (value.isBlank())
        {
            errors.add(new ApiException.FieldError(field, "required", field + " must be a non-empty string"));
            return null;
        }
        return value;
    }

    private static String optionalTextOrNull(JsonObject body, String field, List<ApiException.FieldError> errors)
    {
        var el = body.get(field);
        if (el == null || el.isJsonNull())
            return null;
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString())
        {
            errors.add(new ApiException.FieldError(field, "invalid-type", field + " must be a string or null"));
            return null;
        }
        return el.getAsString();
    }

    private static LocalDateTime requireDateTime(JsonObject body, String field, List<ApiException.FieldError> errors)
    {
        var value = requireText(body, field, errors);
        if (value == null)
            return null;
        try
        {
            if (value.contains("T"))
                return LocalDateTime.parse(value).withNano(0);
            return LocalDate.parse(value).atStartOfDay();
        }
        catch (DateTimeParseException e)
        {
            errors.add(new ApiException.FieldError(field, "invalid-value",
                            field + " must be an ISO local date (YYYY-MM-DD) or date-time (YYYY-MM-DDTHH:mm:ss)"));
            return null;
        }
    }

    private static LocalDate optionalDate(JsonObject body, String field, List<ApiException.FieldError> errors)
    {
        var el = body.get(field);
        if (el == null || el.isJsonNull())
            return null;
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString())
        {
            errors.add(new ApiException.FieldError(field, "invalid-type", field + " must be a date string or null"));
            return null;
        }
        return CalcParams.date(field, el.getAsString(), errors);
    }

    private static String optionalCurrency(JsonObject body, String field, List<ApiException.FieldError> errors)
    {
        var el = body.get(field);
        if (el == null || el.isJsonNull())
            return null;
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString())
        {
            errors.add(new ApiException.FieldError(field, "invalid-type", field + " must be a currency code string"));
            return null;
        }
        var code = el.getAsString();
        if (CurrencyUnit.getInstance(code) == null)
        {
            errors.add(new ApiException.FieldError(field, "unknown-currency", code + " is not a known currency"));
            return null;
        }
        return code;
    }

    private static Long requirePositiveAmount(JsonObject body, String field, List<ApiException.FieldError> errors)
    {
        return parseScaledDecimal(body, field, Values.Amount.precision(), true, true, errors);
    }

    private static Long requireNonNegativeAmount(JsonObject body, String field, List<ApiException.FieldError> errors)
    {
        return parseScaledDecimal(body, field, Values.Amount.precision(), true, false, errors);
    }

    private static Long optionalNonNegativeAmount(JsonObject body, String field, List<ApiException.FieldError> errors)
    {
        return parseScaledDecimal(body, field, Values.Amount.precision(), false, false, errors);
    }

    private static Long requirePositiveShares(JsonObject body, String field, List<ApiException.FieldError> errors)
    {
        return parseScaledDecimal(body, field, Values.Share.precision(), true, true, errors);
    }

    private static Long optionalNonNegativeShares(JsonObject body, String field, List<ApiException.FieldError> errors)
    {
        return parseScaledDecimal(body, field, Values.Share.precision(), false, false, errors);
    }

    private static Long parseScaledDecimal(JsonObject body, String field, int precision, boolean required,
                    boolean strictlyPositive, List<ApiException.FieldError> errors)
    {
        var el = body.get(field);
        if (el == null || el.isJsonNull())
        {
            if (required)
                errors.add(new ApiException.FieldError(field, "required", field + " is required"));
            return null;
        }
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber())
        {
            errors.add(new ApiException.FieldError(field, "invalid-type", field + " must be a number"));
            return null;
        }

        BigDecimal bd;
        try
        {
            bd = el.getAsBigDecimal();
        }
        catch (NumberFormatException e)
        {
            errors.add(new ApiException.FieldError(field, "invalid-value", field + " must be a finite decimal number"));
            return null;
        }

        if (strictlyPositive && bd.signum() <= 0)
        {
            errors.add(new ApiException.FieldError(field, "invalid-range", field + " must be greater than zero"));
            return null;
        }
        if (!strictlyPositive && bd.signum() < 0)
        {
            errors.add(new ApiException.FieldError(field, "invalid-range", field + " must be non-negative"));
            return null;
        }

        var normalized = bd.signum() == 0 ? BigDecimal.ZERO : bd.stripTrailingZeros();
        if (normalized.scale() > precision)
        {
            errors.add(new ApiException.FieldError(field, "invalid-value",
                            field + " has more than " + precision + " decimal places"));
            return null;
        }

        try
        {
            return normalized.movePointRight(precision).longValueExact();
        }
        catch (ArithmeticException e)
        {
            errors.add(new ApiException.FieldError(field, "invalid-range", field + " is out of range"));
            return null;
        }
    }

    private static Account requireAccount(Client client, JsonObject body, String field,
                    List<ApiException.FieldError> errors)
    {
        var uuid = requireText(body, field, errors);
        if (uuid == null)
            return null;
        return resolveOptionalAccount(client, field, uuid, errors);
    }

    private static Portfolio requirePortfolio(Client client, JsonObject body, String field,
                    List<ApiException.FieldError> errors)
    {
        var uuid = requireText(body, field, errors);
        if (uuid == null)
            return null;
        return resolveOptionalPortfolio(client, field, uuid, errors);
    }

    private static Security requireSecurity(Client client, JsonObject body, String field,
                    List<ApiException.FieldError> errors)
    {
        var uuid = requireText(body, field, errors);
        if (uuid == null)
            return null;
        return resolveOptionalSecurity(client, field, uuid, errors);
    }

    private static Security requireSecurityWithCurrency(Client client, JsonObject body, String field,
                    List<ApiException.FieldError> errors)
    {
        var security = requireSecurity(client, body, field, errors);
        if (security != null && security.getCurrencyCode() == null)
        {
            errors.add(new ApiException.FieldError(field, "invalid-value",
                            "instrument has no currency and cannot be used in portfolio transactions"));
            return null;
        }
        return security;
    }

    private static Security optionalSecurity(Client client, JsonObject body, String field,
                    List<ApiException.FieldError> errors)
    {
        var el = body.get(field);
        if (el == null || el.isJsonNull())
            return null;
        var uuid = requireText(body, field, errors);
        if (uuid == null)
            return null;
        return resolveOptionalSecurity(client, field, uuid, errors);
    }
}
