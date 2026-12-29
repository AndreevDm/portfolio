package name.abuchen.portfolio.rest.internal;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.closeTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;

import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.Assert;
import org.junit.Test;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import name.abuchen.portfolio.junit.AccountBuilder;
import name.abuchen.portfolio.junit.PortfolioBuilder;
import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.model.AccountTransaction;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.Transaction.Unit;
import name.abuchen.portfolio.money.ExchangeRateProviderFactory;
import name.abuchen.portfolio.money.Values;

@SuppressWarnings("nls")
public class TransactionsHandlerTest
{
    private static JsonObject json(String body)
    {
        return JsonParser.parseString(body).getAsJsonObject();
    }

    @Test
    public void testBndReconciliationWorkflowAndCashBalance()
    {
        var client = new Client();
        var revolut = new AccountBuilder("EUR").addTo(client);
        revolut.setName("Revolut (EUR)");
        var bndCash = new AccountBuilder("EUR").addTo(client);
        bndCash.setName("BND (EUR)");
        var bndDepot = new PortfolioBuilder(bndCash).addTo(client);
        bndDepot.setName("BND Depot");

        var fund = new SecurityBuilder("EUR").addTo(client);
        fund.setName("BND World Index Fund Hedged");

        // 1. Inbound transfer from Revolut -> BND (EUR)
        var transfer = TransactionsHandler.create(client, json("{" //
                        + "\"type\":\"TRANSFER\"," //
                        + "\"date\":\"2026-06-01T12:00:00\"," //
                        + "\"fromCashAccount\":\"" + revolut.getUUID() + "\"," //
                        + "\"toCashAccount\":\"" + bndCash.getUUID() + "\"," //
                        + "\"amount\":4576.00," //
                        + "\"note\":\"Monthly deposit ünïcödé\"" //
                        + "}")).getAsJsonObject();

        assertThat(transfer.get("type").getAsString(), is("TRANSFER"));
        assertThat(transfer.get("note").getAsString(), is("Monthly deposit ünïcödé"));

        // 2. Buy initially off by 1 cent (4575.99 vs 4576.00)
        var buy = TransactionsHandler.create(client, json("{" //
                        + "\"type\":\"BUY\"," //
                        + "\"date\":\"2026-06-04T12:00:00\"," //
                        + "\"cashAccount\":\"" + bndCash.getUUID() + "\"," //
                        + "\"investmentAccount\":\"" + bndDepot.getUUID() + "\"," //
                        + "\"instrument\":\"" + fund.getUUID() + "\"," //
                        + "\"shares\":112.123456," //
                        + "\"amount\":4575.99" //
                        + "}")).getAsJsonObject();

        var buyUuid = buy.get("uuid").getAsString();
        var buyAccountLegUuid = buy.get("linkedUuid").getAsString();

        // 3. Dividend credit + service fee on 2026-06-05
        TransactionsHandler.create(client, json("{" //
                        + "\"type\":\"DIVIDENDS\"," //
                        + "\"date\":\"2026-06-05T12:00:00\"," //
                        + "\"cashAccount\":\"" + bndCash.getUUID() + "\"," //
                        + "\"instrument\":\"" + fund.getUUID() + "\"," //
                        + "\"amount\":260.23," //
                        + "\"exDate\":\"2026-06-03\"" //
                        + "}"));
        TransactionsHandler.create(client, json("{" //
                        + "\"type\":\"FEES\"," //
                        + "\"date\":\"2026-06-05T12:01:00\"," //
                        + "\"cashAccount\":\"" + bndCash.getUUID() + "\"," //
                        + "\"instrument\":\"" + fund.getUUID() + "\"," //
                        + "\"amount\":39.03" //
                        + "}"));
        TransactionsHandler.create(client, json("{" //
                        + "\"type\":\"BUY\"," //
                        + "\"date\":\"2026-06-05T12:02:00\"," //
                        + "\"cashAccount\":\"" + bndCash.getUUID() + "\"," //
                        + "\"investmentAccount\":\"" + bndDepot.getUUID() + "\"," //
                        + "\"instrument\":\"" + fund.getUUID() + "\"," //
                        + "\"shares\":5.42," //
                        + "\"amount\":221.20" //
                        + "}"));

        // Listing by BND cash account shows ALL 5 canonical events (including
        // inbound transfer and buys) with no duplicates, and balance = 0.01 EUR
        var listed = TransactionsHandler.list(client, bndCash.getUUID(), null, null, null, null, "2026-06-30", null,
                        null).getAsJsonObject();
        assertThat(listed.get("totalCount").getAsInt(), is(5));
        assertThat(listed.getAsJsonArray("items").size(), is(5));
        assertThat(listed.getAsJsonObject("cashBalance").get("value").getAsDouble(), is(0.01));
        assertThat(listed.getAsJsonArray("items").get(0).getAsJsonObject().get("type").getAsString(), is("TRANSFER"));

        // Fix the 1-cent rounding discrepancy via the linked account leg UUID
        var patched = TransactionsHandler.patch(client, buyAccountLegUuid, json("{\"amount\":4576.00}"))
                        .getAsJsonObject();
        assertThat(patched.get("uuid").getAsString(), is(buyUuid));
        assertThat(patched.getAsJsonObject("amount").get("value").getAsDouble(), is(4576.0));

        // Cash balance is now exactly 0.00 EUR
        var reconciled = TransactionsHandler.list(client, bndCash.getUUID(), null, null, null, null, "2026-06-30",
                        null, null).getAsJsonObject();
        assertThat(reconciled.getAsJsonObject("cashBalance").get("value").getAsDouble(), is(0.0));
    }

    @Test
    public void testBuySellUnitsStayOnlyOnPortfolioLegAndPreserveSiblingUnits()
    {
        var client = new Client();
        var account = new AccountBuilder("EUR").addTo(client);
        var portfolio = new PortfolioBuilder(account).addTo(client);
        var security = new SecurityBuilder("EUR").addTo(client);

        var created = TransactionsHandler.create(client, json("{" //
                        + "\"type\":\"BUY\"," //
                        + "\"date\":\"2026-03-10T10:00:00\"," //
                        + "\"cashAccount\":\"" + account.getUUID() + "\"," //
                        + "\"investmentAccount\":\"" + portfolio.getUUID() + "\"," //
                        + "\"instrument\":\"" + security.getUUID() + "\"," //
                        + "\"shares\":10," //
                        + "\"amount\":1015.50," //
                        + "\"fee\":10.00," //
                        + "\"tax\":5.50" //
                        + "}")).getAsJsonObject();

        var ptx = portfolio.getTransactions().get(0);
        var atx = account.getTransactions().get(0);
        assertThat(ptx.getUnitSum(Unit.Type.FEE).getAmount(), is(1000L));
        assertThat(ptx.getUnitSum(Unit.Type.TAX).getAmount(), is(550L));
        assertThat("account leg must not carry units", atx.getUnits().count(), is(0L));

        // Updating only fee must preserve tax and still keep account leg clean
        var patched = TransactionsHandler.patch(client, created.get("uuid").getAsString(), json("{\"fee\":12.00}"))
                        .getAsJsonObject();
        assertThat(patched.getAsJsonObject("fees").get("value").getAsDouble(), is(12.0));
        assertThat(patched.getAsJsonObject("taxes").get("value").getAsDouble(), is(5.5));
        assertThat(ptx.getUnitSum(Unit.Type.FEE).getAmount(), is(1200L));
        assertThat(ptx.getUnitSum(Unit.Type.TAX).getAmount(), is(550L));
        assertThat("account leg must still carry no units", atx.getUnits().count(), is(0L));
    }

    @Test
    public void testCrossCurrencyTransferCreatePatchAndDeleteViaLinkedLeg()
    {
        var client = new Client();
        var eur = new AccountBuilder("EUR").addTo(client);
        var usd = new AccountBuilder("USD").addTo(client);

        var created = TransactionsHandler.create(client, json("{" //
                        + "\"type\":\"TRANSFER\"," //
                        + "\"date\":\"2026-04-01\"," //
                        + "\"fromCashAccount\":\"" + eur.getUUID() + "\"," //
                        + "\"toCashAccount\":\"" + usd.getUUID() + "\"," //
                        + "\"amount\":1000.00," //
                        + "\"targetAmount\":1100.00" //
                        + "}")).getAsJsonObject();

        assertThat(created.getAsJsonObject("amount").get("currency").getAsString(), is("EUR"));
        assertThat(created.getAsJsonObject("targetAmount").get("value").getAsDouble(), is(1100.0));
        assertThat(created.getAsJsonObject("targetAmount").get("currency").getAsString(), is("USD"));
        assertThat(created.has("exchangeRate"), is(true));

        var linkedUuid = created.get("linkedUuid").getAsString();
        var fetched = TransactionsHandler.get(client, linkedUuid).getAsJsonObject();
        assertThat(fetched.get("uuid").getAsString(), is(created.get("uuid").getAsString()));

        // Patch targetAmount and date
        var updated = TransactionsHandler.patch(client, linkedUuid,
                        json("{\"targetAmount\":1120.00,\"date\":\"2026-04-02T09:30:00\"}")).getAsJsonObject();
        assertThat(updated.getAsJsonObject("targetAmount").get("value").getAsDouble(), is(1120.0));
        assertThat(updated.get("date").getAsString(), is("2026-04-02T09:30:00"));
        assertThat(eur.getTransactions().get(0).getDateTime(), is(LocalDateTime.of(2026, 4, 2, 9, 30, 0)));
        assertThat(usd.getTransactions().get(0).getDateTime(), is(LocalDateTime.of(2026, 4, 2, 9, 30, 0)));
        assertThat(eur.getTransactions().get(0).getUnit(Unit.Type.GROSS_VALUE).orElseThrow().getForex().getAmount(),
                        is(112000L));

        // Delete via target leg removes both legs
        TransactionsHandler.delete(client, linkedUuid);
        assertThat(eur.getTransactions().size(), is(0));
        assertThat(usd.getTransactions().size(), is(0));
    }

    @Test
    public void testForexBuyUpdatesGrossUnitWhenAmountOrFeeChanges()
    {
        var client = new Client();
        var eur = new AccountBuilder("EUR").addTo(client);
        var portfolio = new PortfolioBuilder(eur).addTo(client);
        var stock = new SecurityBuilder("USD").addTo(client);

        var created = TransactionsHandler.create(client, json("{" //
                        + "\"type\":\"BUY\"," //
                        + "\"date\":\"2026-05-10\"," //
                        + "\"cashAccount\":\"" + eur.getUUID() + "\"," //
                        + "\"investmentAccount\":\"" + portfolio.getUUID() + "\"," //
                        + "\"instrument\":\"" + stock.getUUID() + "\"," //
                        + "\"shares\":10," //
                        + "\"amount\":910.00," //
                        + "\"fee\":10.00," //
                        + "\"forexAmount\":1000.00," //
                        + "\"forexCurrency\":\"USD\"" //
                        + "}")).getAsJsonObject();

        var ptx = portfolio.getTransactions().get(0);
        var grossUnit = ptx.getUnit(Unit.Type.GROSS_VALUE).orElseThrow();
        assertThat(grossUnit.getAmount().getAmount(), is(90000L));
        assertThat(grossUnit.getForex().getAmount(), is(100000L));
        assertThat(created.getAsJsonObject("forex").getAsJsonObject("amount").get("value").getAsDouble(), is(1000.0));

        // Updating amount to 930.00 updates gross value to 920.00 and keeps forex
        // 1000 USD consistent
        TransactionsHandler.patch(client, created.get("uuid").getAsString(), json("{\"amount\":930.00}"));
        var updatedUnit = ptx.getUnit(Unit.Type.GROSS_VALUE).orElseThrow();
        assertThat(updatedUnit.getAmount().getAmount(), is(92000L));
        assertThat(updatedUnit.getForex().getAmount(), is(100000L));
    }

    @Test
    public void testMoveTransactionBetweenSameCurrencyAccountsAndRejectMismatch()
    {
        var client = new Client();
        var bnd = new AccountBuilder("EUR").addTo(client);
        var bndPension = new AccountBuilder("EUR").addTo(client);
        var usd = new AccountBuilder("USD").addTo(client);

        var deposit = TransactionsHandler.create(client, json("{" //
                        + "\"type\":\"DEPOSIT\"," //
                        + "\"date\":\"2026-06-01\"," //
                        + "\"cashAccount\":\"" + bnd.getUUID() + "\"," //
                        + "\"amount\":500.00" //
                        + "}")).getAsJsonObject();

        var uuid = deposit.get("uuid").getAsString();

        // Moving to USD account must fail atomically
        try
        {
            TransactionsHandler.patch(client, uuid, json("{\"cashAccount\":\"" + usd.getUUID() + "\"}"));
            Assert.fail("expected ApiException");
        }
        catch (ApiException e)
        {
            assertThat(e.getStatus(), is(422));
            assertThat(bnd.getTransactions().size(), is(1));
            assertThat(usd.getTransactions().size(), is(0));
        }

        // Moving to same-currency EUR account succeeds
        var moved = TransactionsHandler.patch(client, uuid, json("{\"cashAccount\":\"" + bndPension.getUUID() + "\"}"))
                        .getAsJsonObject();
        assertThat(moved.getAsJsonObject("cashAccount").get("uuid").getAsString(), is(bndPension.getUUID()));
        assertThat(bnd.getTransactions().size(), is(0));
        assertThat(bndPension.getTransactions().size(), is(1));
    }

    @Test
    public void testDeliverySecurityTransferTypeChangesAndValidation()
    {
        var client = new Client();
        var a1 = new AccountBuilder("EUR").addTo(client);
        var p1 = new PortfolioBuilder(a1).addTo(client);
        var p2 = new PortfolioBuilder(a1).addTo(client);
        var sec = new SecurityBuilder("EUR").addTo(client);

        var delivery = TransactionsHandler.create(client, json("{" //
                        + "\"type\":\"DELIVERY_INBOUND\"," //
                        + "\"date\":\"2026-01-10\"," //
                        + "\"investmentAccount\":\"" + p1.getUUID() + "\"," //
                        + "\"instrument\":\"" + sec.getUUID() + "\"," //
                        + "\"shares\":5," //
                        + "\"amount\":0" //
                        + "}")).getAsJsonObject();
        assertThat(delivery.get("type").getAsString(), is("DELIVERY_INBOUND"));

        var secTransfer = TransactionsHandler.create(client, json("{" //
                        + "\"type\":\"SECURITY_TRANSFER\"," //
                        + "\"date\":\"2026-01-15\"," //
                        + "\"fromInvestmentAccount\":\"" + p1.getUUID() + "\"," //
                        + "\"toInvestmentAccount\":\"" + p2.getUUID() + "\"," //
                        + "\"instrument\":\"" + sec.getUUID() + "\"," //
                        + "\"shares\":2," //
                        + "\"amount\":200" //
                        + "}")).getAsJsonObject();
        assertThat(secTransfer.get("type").getAsString(), is("SECURITY_TRANSFER"));
        assertThat(p1.getTransactions().size(), is(2));
        assertThat(p2.getTransactions().size(), is(1));

        // Flip delivery type inbound -> outbound
        var flipped = TransactionsHandler
                        .patch(client, delivery.get("uuid").getAsString(), json("{\"type\":\"DELIVERY_OUTBOUND\"}"))
                        .getAsJsonObject();
        assertThat(flipped.get("type").getAsString(), is("DELIVERY_OUTBOUND"));

        // Validation catches multiple errors at once and leaves model clean
        try
        {
            TransactionsHandler.create(client, json("{" //
                            + "\"type\":\"BUY\"," //
                            + "\"date\":\"not-a-date\"," //
                            + "\"cashAccount\":\"missing\"," //
                            + "\"investmentAccount\":\"missing\"," //
                            + "\"instrument\":\"missing\"," //
                            + "\"shares\":-1," //
                            + "\"amount\":10.123" //
                            + "}"));
            Assert.fail("expected ApiException");
        }
        catch (ApiException e)
        {
            assertThat(e.getStatus(), is(422));
            assertThat(e.getErrors().size() >= 5, is(true));
        }

        // Empty patch does not mark file dirty
        var dirty = new AtomicBoolean();
        client.addPropertyChangeListener("dirty", event -> dirty.set(true));
        TransactionsHandler.patch(client, delivery.get("uuid").getAsString(), json("{}"));
        assertThat(dirty.get(), is(false));

        // Clearing note via null works and marks dirty
        TransactionsHandler.patch(client, delivery.get("uuid").getAsString(), json("{\"note\":\"temp\"}"));
        assertThat(dirty.get(), is(true));
        var cleared = TransactionsHandler.patch(client, delivery.get("uuid").getAsString(), json("{\"note\":null}"))
                        .getAsJsonObject();
        assertThat(cleared.has("note"), is(false));
    }

    @Test
    public void testCreateInstrumentDefaultsAndValidation()
    {
        var client = new Client();
        var created = SecuritiesHandler.create(client, json("{" //
                        + "\"name\":\"BND World Index Fund\"," //
                        + "\"isin\":\"NL0012706154\"," //
                        + "\"note\":\"Core fund\"" //
                        + "}")).getAsJsonObject();

        assertThat(created.get("name").getAsString(), is("BND World Index Fund"));
        assertThat(created.get("currencyCode").getAsString(), is("EUR"));
        assertThat(created.get("isin").getAsString(), is("NL0012706154"));
        assertThat(client.getSecurities().size(), is(1));

        var index = SecuritiesHandler.create(client, json("{\"name\":\"Custom Index\",\"currencyCode\":null}"))
                        .getAsJsonObject();
        assertThat(index.get("currencyCode").isJsonNull(), is(true));
        assertThat(client.getSecurities().get(1).getCurrencyCode(), nullValue());

        // Portfolio transaction on currency-less index must be rejected
        var account = new AccountBuilder("EUR").addTo(client);
        var portfolio = new PortfolioBuilder(account).addTo(client);
        try
        {
            TransactionsHandler.create(client, json("{" //
                            + "\"type\":\"BUY\"," //
                            + "\"date\":\"2026-06-01\"," //
                            + "\"cashAccount\":\"" + account.getUUID() + "\"," //
                            + "\"investmentAccount\":\"" + portfolio.getUUID() + "\"," //
                            + "\"instrument\":\"" + index.get("uuid").getAsString() + "\"," //
                            + "\"shares\":1," //
                            + "\"amount\":100" //
                            + "}"));
            Assert.fail("expected ApiException");
        }
        catch (ApiException e)
        {
            assertThat(e.getStatus(), is(422));
            assertThat(e.getErrors().get(0).field(), is("instrument"));
        }
    }

    @Test
    public void testFilteredHoldingsAndPerformanceIsolateSameSecurityAcrossDepots()
    {
        var client = new Client();
        var fund = new SecurityBuilder("EUR") //
                        .addPrice("2025-01-01", Values.Quote.factorize(100)) //
                        .addPrice("2025-12-31", Values.Quote.factorize(120)) //
                        .addTo(client);
        fund.setName("Shared BND Fund");

        // Depot 1: 10 shares + 50 EUR cash
        var bndCash = new AccountBuilder("EUR") //
                        .deposit_("2025-01-01", Values.Amount.factorize(1050)) //
                        .addTo(client);
        bndCash.setName("BND (EUR)");
        var bndDepot = new PortfolioBuilder(bndCash) //
                        .buy(fund, "2025-01-01", Values.Share.factorize(10), Values.Amount.factorize(1000)) //
                        .addTo(client);
        bndDepot.setName("BND Depot");

        // Depot 2: 20 shares (same fund!) + 0 EUR cash, bought mid-year
        var pensionCash = new AccountBuilder("EUR") //
                        .deposit_("2025-01-01", Values.Amount.factorize(2000)) //
                        .addTo(client);
        pensionCash.setName("BND Pension (EUR)");
        var pensionDepot = new PortfolioBuilder(pensionCash) //
                        .buy(fund, "2025-01-01", Values.Share.factorize(20), Values.Amount.factorize(2000)) //
                        .addTo(client);
        pensionDepot.setName("BND Pension Depot");

        // Separate mortgage-like debt account that would distort total assets
        var mortgage = new AccountBuilder("EUR").addTo(client);
        mortgage.setName("Mortgage");
        mortgage.addTransaction(new AccountTransaction(LocalDateTime.of(2025, 1, 1, 0, 0), "EUR",
                        Values.Amount.factorize(50000), null, AccountTransaction.Type.REMOVAL));

        var factory = new ExchangeRateProviderFactory(client);

        // Filtered holdings for Depot 1 + its cash account only: 10*120 + 50 = 1250
        var holdings = HoldingsHandler.list(client, factory, "2025-12-31", "EUR", bndCash.getUUID(),
                        bndDepot.getUUID()).getAsJsonObject();
        assertThat(holdings.getAsJsonObject("totalAssets").get("value").getAsDouble(), is(closeTo(1250.0, 0.01)));
        // Cash account UUID must be the real Account UUID, not ReadOnlyAccount's
        // random UUID
        var cashHolding = holdings.getAsJsonArray("items").asList().stream() //
                        .map(e -> e.getAsJsonObject()) //
                        .filter(o -> "cash-account".equals(o.get("type").getAsString())) //
                        .findFirst().orElseThrow();
        assertThat(cashHolding.get("uuid").getAsString(), is(bndCash.getUUID()));

        // Filtered overall performance for Depot 1 only: opening 1050 -> closing 1250
        var perf = PerformanceHandler.list(client, factory, "2025-01-01", "2025-12-31", "EUR", "fifo",
                        bndCash.getUUID(), bndDepot.getUUID()).getAsJsonObject();
        var breakdown = perf.getAsJsonObject("breakdown");
        assertThat(breakdown.getAsJsonObject("openingValue").get("value").getAsDouble(), is(closeTo(1050.0, 0.01)));
        assertThat(breakdown.getAsJsonObject("closingValue").get("value").getAsDouble(), is(closeTo(1250.0, 0.01)));
        assertThat(perf.get("ttwror").getAsDouble(), is(closeTo(200.0 / 1050.0, 0.001)));

        // Filtered instrument performance isolates Depot 1's 10 shares from Depot 2's 20 shares
        var instPerf = InstrumentPerformanceHandler
                        .get(client, factory, fund.getUUID(), "2025-01-01", "2025-12-31", "EUR", "fifo", "included",
                                        "valuation,gains", bndCash.getUUID(), bndDepot.getUUID())
                        .getAsJsonObject();
        assertThat(instPerf.getAsJsonObject("valuation").get("shares").getAsDouble(), is(10.0));
        assertThat(instPerf.getAsJsonObject("valuation").getAsJsonObject("closingValue").get("value").getAsDouble(),
                        is(closeTo(1200.0, 0.01)));

        // Depot 2 alone has 20 shares and 2400 closing value
        var instPerf2 = InstrumentPerformanceHandler
                        .list(client, factory, "2025-01-01", "2025-12-31", "EUR", "fifo", "included", "valuation",
                                        pensionCash.getUUID(), pensionDepot.getUUID())
                        .getAsJsonObject();
        var row2 = instPerf2.getAsJsonArray("items").get(0).getAsJsonObject();
        assertThat(row2.getAsJsonObject("valuation").get("shares").getAsDouble(), is(20.0));
        assertThat(row2.getAsJsonObject("valuation").getAsJsonObject("closingValue").get("value").getAsDouble(),
                        is(closeTo(2400.0, 0.01)));
    }

    @Test
    public void testListFiltersTypeRangePaginationAndRejectUnknownAccount()
    {
        var client = new Client();
        var account = new AccountBuilder("EUR").addTo(client);
        var portfolio = new PortfolioBuilder(account).addTo(client);
        var security = new SecurityBuilder("EUR").addTo(client);

        TransactionsHandler.create(client, json("{\"type\":\"DEPOSIT\",\"date\":\"2026-01-05\",\"cashAccount\":\""
                        + account.getUUID() + "\",\"amount\":1000}"));
        TransactionsHandler.create(client, json("{\"type\":\"BUY\",\"date\":\"2026-02-10\",\"cashAccount\":\""
                        + account.getUUID() + "\",\"investmentAccount\":\"" + portfolio.getUUID()
                        + "\",\"instrument\":\"" + security.getUUID() + "\",\"shares\":5,\"amount\":500}"));
        TransactionsHandler.create(client, json("{\"type\":\"FEES\",\"date\":\"2026-03-15\",\"cashAccount\":\""
                        + account.getUUID() + "\",\"amount\":10}"));

        var filtered = TransactionsHandler.list(client, null, null, null, "DEPOSIT,FEES", "2026-01-01", "2026-03-31",
                        "1", "1").getAsJsonObject();
        assertThat(filtered.get("totalCount").getAsInt(), is(2));
        assertThat(filtered.getAsJsonArray("items").size(), is(1));
        assertThat(filtered.getAsJsonArray("items").get(0).getAsJsonObject().get("type").getAsString(), is("FEES"));

        // PortfolioTransaction standalone SELL -> verify only BUY/SELL filter matches
        assertThat(portfolio.getTransactions().get(0).getType(), is(PortfolioTransaction.Type.BUY));

        // Unknown cashAccount filter yields 400 invalid-request with unknown-entity
        try
        {
            TransactionsHandler.list(client, "no-such-account", null, null, null, null, null, null, null);
            Assert.fail("expected ApiException");
        }
        catch (ApiException e)
        {
            assertThat(e.getStatus(), is(400));
            assertThat(e.getErrors().get(0).code(), is("unknown-entity"));
        }
    }
}
