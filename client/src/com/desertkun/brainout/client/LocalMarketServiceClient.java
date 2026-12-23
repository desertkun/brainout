package com.desertkun.brainout.client;

import com.desertkun.brainout.BrainOutClient;
import org.anthillplatform.runtime.AnthillRuntime;
import org.anthillplatform.runtime.requests.Request;
import org.anthillplatform.runtime.services.LoginService;
import org.anthillplatform.runtime.services.MarketService;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * Client-side market proxy for offline hosting.
 *
 * <p>Online, the market menus talk to the anthill platform through the default
 * {@link MarketService}. Offline there is no platform, so the reads the menus perform
 * (market items, market settings, order listings) are routed through the game server
 * here, where the file-backed {@code LocalMarketService} of the hosted stack holds the
 * data and {@code PlayerHandlers} exposes those reads as the {@code get_market_items},
 * {@code get_market_settings} and {@code list_market_orders} requests. The writes never
 * come through this class — they already travel via {@code SocialController.sendRequest}
 * to the pre-existing server handlers.</p>
 *
 * <p>The access token parameter is ignored: offline the server resolves the identity
 * from the player connection (the offline account). Callbacks fire on the render thread
 * because {@link SocialController} posts success and error there. The {@code Request}
 * argument of the callbacks is null — no menu call site uses it. Failures complete with
 * an empty list, never null: some call sites iterate the entries without checking the
 * result first.</p>
 */
public class LocalMarketServiceClient extends MarketService
{
    public LocalMarketServiceClient(AnthillRuntime runtime, String location)
    {
        super(runtime, location);
    }

    @Override
    public void getMarketItems(String market, LoginService.AccessToken token,
        GetMarketItemsCallback callback)
    {
        BrainOutClient.SocialController.sendRequest("get_market_items", new JSONObject(),
            new SocialController.RequestCallback()
            {
                @Override
                public void success(JSONObject response)
                {
                    List<MarketItemEntry> entries = new ArrayList<>();

                    JSONArray items = response.optJSONArray("items");

                    if (items != null)
                    {
                        for (int i = 0; i < items.length(); i++)
                        {
                            JSONObject json = items.optJSONObject(i);

                            if (json != null)
                            {
                                entries.add(new MarketItemEntry(
                                    json.optString("name", ""),
                                    json.optInt("amount", 0),
                                    json.optJSONObject("payload")));
                            }
                        }
                    }

                    callback.complete(null, Request.Result.success, entries);
                }

                @Override
                public void error(String reason)
                {
                    callback.complete(null, Request.Result.failed, new ArrayList<>());
                }
            });
    }

    /**
     * The platform has no offline single-item endpoint and the base implementation would
     * issue a real HTTP GET against the relative platform path (which crashes the client
     * without a base URL — this is what the RU balance read used to do). Reuse the bulk
     * read above and filter locally; the market store is a small file, so the extra
     * transfer is negligible. The only caller is {@code MarketUtils.GetMarketRU}, which
     * accepts success and notFound alike; a missing item reports notFound with amount 0.
     */
    @Override
    public void getMarketItem(String market, String itemName, JSONObject payload,
        LoginService.AccessToken token, GetMarketItemCallback callback)
    {
        getMarketItems(market, token, new GetMarketItemsCallback()
        {
            @Override
            public void complete(Request request, Request.Result result, List<MarketItemEntry> entries)
            {
                if (result != Request.Result.success)
                {
                    callback.complete(null, result, 0);
                    return;
                }

                int amount = 0;
                boolean found = false;

                for (MarketItemEntry entry : entries)
                {
                    if (!itemName.equals(entry.name) || !payloadMatches(entry.payload, payload))
                    {
                        continue;
                    }

                    found = true;
                    amount += entry.amount;
                }

                callback.complete(null, found ? Request.Result.success : Request.Result.notFound, amount);
            }
        });
    }

    private static boolean payloadMatches(JSONObject have, JSONObject want)
    {
        boolean haveEmpty = have == null || have.length() == 0;
        boolean wantEmpty = want == null || want.length() == 0;

        if (haveEmpty || wantEmpty)
        {
            return haveEmpty && wantEmpty;
        }

        try
        {
            return have.similar(want);
        }
        catch (Exception e)
        {
            return false;
        }
    }

    @Override
    public void getMarketSettings(String market, LoginService.AccessToken token,
        GetMarketSettingsCallback callback)
    {
        BrainOutClient.SocialController.sendRequest("get_market_settings", new JSONObject(),
            new SocialController.RequestCallback()
            {
                @Override
                public void success(JSONObject response)
                {
                    callback.complete(null, Request.Result.success, response);
                }

                @Override
                public void error(String reason)
                {
                    callback.complete(null, Request.Result.failed, null);
                }
            });
    }

    @Override
    public void listMyOrders(String market, LoginService.AccessToken token,
        ListMarketOrdersCallback callback)
    {
        JSONObject args = new JSONObject();

        try
        {
            args.put("mine", true);
        }
        catch (JSONException ignore)
        {
        }

        sendOrdersRequest(args, callback);
    }

    @Override
    public void listOrders(String market, String accountFilter, String giveItemFilter,
        int giveAmountValue, ListOrderComparison giveAmountComparison, JSONObject giveItemPayloadFilter,
        String takeItem, int takeAmountValue, ListOrderComparison takeAmountComparison,
        JSONObject takePayloadFilter, MarkerEntriesOrder order, LoginService.AccessToken token,
        ListMarketOrdersCallback callback)
    {
        // The 13-param overload carries no pagination, so delegate to the 15-param form with
        // the platform's own defaults (offset 0, limit 1000), mirroring MarketService.
        listOrders(market, accountFilter, giveItemFilter, giveAmountValue, giveAmountComparison,
            giveItemPayloadFilter, takeItem, takeAmountValue, takeAmountComparison, takePayloadFilter,
            order, token, callback, 0, 1000);
    }

    @Override
    public void listOrders(String market, String accountFilter, String giveItemFilter,
        int giveAmountValue, ListOrderComparison giveAmountComparison, JSONObject giveItemPayloadFilter,
        String takeItem, int takeAmountValue, ListOrderComparison takeAmountComparison,
        JSONObject takePayloadFilter, MarkerEntriesOrder order, LoginService.AccessToken token,
        ListMarketOrdersCallback callback, int offset, int limit)
    {
        JSONObject args = new JSONObject();

        try
        {
            if (accountFilter != null)
            {
                args.put("account", accountFilter);
            }

            if (giveItemFilter != null)
            {
                args.put("give_item", giveItemFilter);
            }

            if (giveItemPayloadFilter != null)
            {
                args.put("give_item_payload", giveItemPayloadFilter);
            }

            if (takeItem != null)
            {
                args.put("take_item", takeItem);
            }

            args.put("order", order != null ? order.name() : MarkerEntriesOrder.none.name());
            args.put("offset", offset);
            args.put("limit", limit);
        }
        catch (JSONException ignore)
        {
        }

        sendOrdersRequest(args, callback);
    }

    private void sendOrdersRequest(JSONObject args, ListMarketOrdersCallback callback)
    {
        BrainOutClient.SocialController.sendRequest("list_market_orders", args,
            new SocialController.RequestCallback()
            {
                @Override
                public void success(JSONObject response)
                {
                    List<MarketOrderEntry> entries = new ArrayList<>();

                    JSONArray orders = response.optJSONArray("orders");

                    if (orders != null)
                    {
                        for (int i = 0; i < orders.length(); i++)
                        {
                            JSONObject json = orders.optJSONObject(i);

                            if (json != null)
                            {
                                entries.add(jsonToOrder(json));
                            }
                        }
                    }

                    callback.complete(null, Request.Result.success, entries);
                }

                @Override
                public void error(String reason)
                {
                    callback.complete(null, Request.Result.failed, new ArrayList<>());
                }
            });
    }

    private static MarketOrderEntry jsonToOrder(JSONObject json)
    {
        MarketOrderEntry entry = new MarketOrderEntry();

        entry.orderId = json.optString("order_id", null);
        entry.ownerId = json.optString("owner_id", null);
        entry.giveItem = json.optString("give_item", null);
        entry.takeItem = json.optString("take_item", null);
        entry.giveAmount = json.optInt("give_amount", 0);
        entry.takeAmount = json.optInt("take_amount", 0);
        entry.available = json.optInt("available", 0);
        entry.givePayload = json.optJSONObject("give_payload");
        entry.takePayload = json.optJSONObject("take_payload");
        entry.orderPayload = json.optJSONObject("payload");
        entry.time = new Date(json.optLong("time", System.currentTimeMillis()));
        entry.deadline = new Date(json.optLong("deadline", System.currentTimeMillis()));

        return entry;
    }
}