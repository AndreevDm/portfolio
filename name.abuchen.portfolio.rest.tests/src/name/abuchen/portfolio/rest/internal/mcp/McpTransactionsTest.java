package name.abuchen.portfolio.rest.internal.mcp;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import org.eclipse.core.runtime.preferences.IEclipsePreferences;
import org.eclipse.core.runtime.preferences.InstanceScope;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import name.abuchen.portfolio.junit.AccountBuilder;
import name.abuchen.portfolio.junit.PortfolioBuilder;
import name.abuchen.portfolio.model.Account;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.rest.ApiRoutes;
import name.abuchen.portfolio.rest.ClientStore;
import name.abuchen.portfolio.rest.FileAccessRegistry;
import name.abuchen.portfolio.rest.PairingService;
import name.abuchen.portfolio.rest.RestApiServer;
import name.abuchen.portfolio.rest.testsupport.FakeHost;

/**
 * End-to-end MCP JSON-RPC tests for instrument creation, transaction CRUD, and
 * account-filtered performance evaluation over the real HTTP server.
 */
@SuppressWarnings("nls")
public class McpTransactionsTest
{
    private static final String TOKEN = "test-token";
    private static final String FILE = "/tmp/mcp-tx.portfolio";

    private IEclipsePreferences node;
    private RestApiServer server;
    private HttpClient http;
    private Client client;
    private Account cash;
    private Portfolio depot;

    @Before
    public void setUp() throws Exception
    {
        client = new Client();
        cash = new AccountBuilder("EUR").addTo(client);
        cash.setName("BND (EUR)");
        depot = new PortfolioBuilder(cash).addTo(client);
        depot.setName("BND Depot");

        node = InstanceScope.INSTANCE.getNode("rest-test-" + UUID.randomUUID());
        var registry = new FileAccessRegistry(node);
        registry.setEnabled(FILE, true);
        registry.setAlias(FILE, "main");

        var host = new FakeHost(List.of(new FakeHost.FakeOpenFile(FILE, "main.portfolio", client)));
        var router = ApiRoutes.create(registry, host,
                        new PairingService(new ClientStore(Path.of("target", "unused-client-store")), host));

        server = new RestApiServer(0, TOKEN::equals, router);
        server.start();
        http = HttpClient.newHttpClient();
    }

    @After
    public void tearDown() throws Exception
    {
        server.stop();
        node.removeNode();
    }

    @Test
    public void testFullMcpTransactionAndFilteredPerformanceFlow() throws Exception
    {
        // 1. Create instrument via MCP
        var createInst = callTool("pp_create_instrument", "{\"file\":\"main\",\"name\":\"BND World\",\"isin\":\"NL0012706154\"}");
        assertThat(isError(createInst), is(false));
        assertThat(text(createInst), containsString("not saved to disk"));
        var instUuid = extractJson(createInst).get("uuid").getAsString();

        // 2. Deposit + Buy via MCP
        var dep = callTool("pp_create_transaction", "{\"file\":\"main\",\"type\":\"DEPOSIT\",\"date\":\"2026-01-02T12:00:00\","
                        + "\"cashAccount\":\"" + cash.getUUID() + "\",\"amount\":1000}");
        assertThat(isError(dep), is(false));

        var buy = callTool("pp_create_transaction", "{\"file\":\"main\",\"type\":\"BUY\",\"date\":\"2026-01-02T12:01:00\","
                        + "\"cashAccount\":\"" + cash.getUUID() + "\",\"investmentAccount\":\"" + depot.getUUID()
                        + "\",\"instrument\":\"" + instUuid + "\",\"shares\":10,\"amount\":999.99}");
        assertThat(isError(buy), is(false));
        assertThat(text(buy), containsString("no timezone"));
        var buyUuid = extractJson(buy).get("uuid").getAsString();

        // 3. Patch rounding cent via MCP
        var patched = callTool("pp_update_transaction", "{\"file\":\"main\",\"uuid\":\"" + buyUuid + "\",\"amount\":1000}");
        assertThat(isError(patched), is(false));
        assertThat(text(patched), containsString("not saved to disk"));

        // 4. List transactions via MCP: cashBalance = 0, totalCount = 2
        var listed = callTool("pp_list_transactions", "{\"file\":\"main\",\"cashAccount\":\"" + cash.getUUID() + "\"}");
        assertThat(isError(listed), is(false));
        var listedJson = extractJson(listed);
        assertThat(listedJson.get("totalCount").getAsInt(), is(2));
        assertThat(listedJson.getAsJsonObject("cashBalance").get("value").getAsDouble(), is(0.0));

        // 5. Filtered performance via MCP accepts array cashAccounts / investmentAccounts
        var perf = callTool("pp_get_overall_performance",
                        "{\"file\":\"main\",\"openingDate\":\"2026-01-01\",\"closingDate\":\"2026-06-01\","
                                        + "\"cashAccounts\":[\"" + cash.getUUID() + "\"],"
                                        + "\"investmentAccounts\":[\"" + depot.getUUID() + "\"]}");
        assertThat(isError(perf), is(false));
        assertThat(text(perf), containsString("fractions, not percentages"));

        // 6. Delete buy via MCP removes both legs
        var deleted = callTool("pp_delete_transaction", "{\"file\":\"main\",\"uuid\":\"" + buyUuid + "\"}");
        assertThat(isError(deleted), is(false));
        assertThat(depot.getTransactions().size(), is(0));
        assertThat(cash.getTransactions().size(), is(1));
    }

    private JsonObject callTool(String tool, String arguments) throws Exception
    {
        var payload = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool
                        + "\",\"arguments\":" + arguments + "}}";
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getPort() + "/mcp"))
                        .header("Authorization", "Bearer " + TOKEN)
                        .POST(HttpRequest.BodyPublishers.ofString(payload)).build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode(), is(200));
        return JsonParser.parseString(response.body()).getAsJsonObject().getAsJsonObject("result");
    }

    private static boolean isError(JsonObject result)
    {
        return result.has("isError") && result.get("isError").getAsBoolean();
    }

    private static String text(JsonObject result)
    {
        return result.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
    }

    private static JsonObject extractJson(JsonObject result)
    {
        var body = text(result);
        var end = body.indexOf("\n\n");
        var jsonPart = end >= 0 ? body.substring(0, end) : body;
        return JsonParser.parseString(jsonPart).getAsJsonObject();
    }
}
