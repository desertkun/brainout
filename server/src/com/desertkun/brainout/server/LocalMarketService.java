package com.desertkun.brainout.server;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.files.FileHandle;
import com.desertkun.brainout.Constants;
import com.esotericsoftware.minlog.Log;
import org.anthillplatform.runtime.AnthillRuntime;
import org.anthillplatform.runtime.requests.Request;
import org.anthillplatform.runtime.services.LoginService;
import org.anthillplatform.runtime.services.MarketService;
import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Date;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;

/**
 * A file-backed {@link MarketService} for offline hosting.
 *
 * <p>The online market lives on the anthill platform; offline there is no platform, so
 * {@code MarketService.Get()} is null and every market handler fails. This service replaces
 * it (see {@link BrainOutServer}'s local-market registration) with a JSON store in the
 * server working directory — {@value #STORE_FILE} — shared by every server of the hosted
 * stack, since they all run from the same directory.</p>
 *
 * <p>Offline there is exactly one identity: {@code PlayerClient.setupOfflineProfile()} pins
 * the account to {@link ServerConstants.Online#OFFLINE_ACCOUNT} and the access token stays
 * null, so a null token simply means "the offline account". Everything — the stored items,
 * the ru balance and the orders — belongs to that one account, which matches the shared
 * {@code default-profile.json} the whole offline stack runs as.</p>
 *
 * <p>Item entries are keyed by (name, payload): {@code updateMarketItems} is a delta API
 * (+amount puts, −amount gets) and the payload is part of the identity — the real-estate
 * handlers rely on swapping a payload for a modified one. Payloads are matched through a
 * canonical (sorted-keys) rendering so a JSON round trip through the store file does not
 * change an item's identity.</p>
 *
 * <p>Posting an order escrows the items (they leave the owner's storage and travel with the
 * order); fulfilling moves them to the buyer and the ru the other way; cancelling returns
 * whatever is left. Expired orders are purged on load and their escrow returned.</p>
 *
 * <p>Every operation re-reads the file under a {@link FileLock}, so the three JVMs of the
 * hosted stack see each other's writes. Callbacks are invoked synchronously on the calling
 * (game) thread; every caller in this codebase already defers the callback body through
 * {@code BrainOutServer.PostRunnable}, so that is safe. The {@code Request} argument of the
 * callbacks is null — no caller uses it.</p>
 */
public class LocalMarketService extends MarketService
{
    public static final String STORE_FILE = "local-market.json";

    private static final String RU = "ru";

    public LocalMarketService(AnthillRuntime runtime, String location)
    {
        super(runtime, location);
    }

    // ---------------------------------------------------------------------
    // identity
    // ---------------------------------------------------------------------

    private static String ownerOf(LoginService.AccessToken token)
    {
        if (token == null || token.get() == null || token.get().isEmpty())
        {
            return ServerConstants.Online.OFFLINE_ACCOUNT;
        }

        return token.get();
    }

    // ---------------------------------------------------------------------
    // storage
    // ---------------------------------------------------------------------

    /**
     * Stable identity of a stored item: name plus a sorted-keys rendering of the payload,
     * so equal items always produce the same key regardless of key insertion order.
     */
    private static String itemKey(String name, JSONObject payload)
    {
        return name + "|" + canonicalPayload(payload);
    }

    private static String canonicalPayload(JSONObject payload)
    {
        if (payload == null)
        {
            return "{}";
        }

        try
        {
            return sortKeys(payload).toString();
        }
        catch (Exception e)
        {
            return payload.toString();
        }
    }

    private static JSONObject sortKeys(JSONObject obj) throws Exception
    {
        JSONObject out = new JSONObject();
        List<String> names = new ArrayList<>();
        for (Iterator<String> it = obj.keys(); it.hasNext(); )
        {
            names.add(it.next());
        }
        java.util.Collections.sort(names);

        for (String name : names)
        {
            Object value = obj.get(name);
            out.put(name, sortValue(value));
        }

        return out;
    }

    private static Object sortValue(Object value) throws Exception
    {
        if (value instanceof JSONObject)
        {
            return sortKeys((JSONObject) value);
        }

        if (value instanceof JSONArray)
        {
            JSONArray arr = (JSONArray) value;
            JSONArray out = new JSONArray();
            for (int i = 0; i < arr.length(); i++)
            {
                out.put(sortValue(arr.get(i)));
            }
            return out;
        }

        return value;
    }

    private static JSONObject readStore()
    {
        FileHandle handle = Gdx.files.local(STORE_FILE);

        if (!handle.exists())
        {
            return null;
        }

        try
        {
            return new JSONObject(handle.readString("UTF-8"));
        }
        catch (Exception e)
        {
            if (Log.ERROR) Log.error("Local market store is corrupted: " + e.getMessage());
            return null;
        }
    }

    private static void writeStore(JSONObject store)
    {
        try
        {
            Gdx.files.local(STORE_FILE).writeString(store.toString(2), false, "UTF-8");
        }
        catch (Exception e)
        {
            if (Log.ERROR) Log.error("Could not write the local market store: " + e.getMessage());
        }
    }

    /**
     * Runs {@code body} with the store file locked, so the several JVMs of the hosted
     * stack never interleave a read-modify-write. The store is re-read inside the lock;
     * a null store means "first run" and gets seeded.
     */
    private interface StoreOp<T>
    {
        T apply(JSONObject store);
    }

    private <T> T withStore(StoreOp<T> body)
    {
        FileHandle handle = Gdx.files.local(STORE_FILE);
        RandomAccessFile raf = null;
        FileLock lock = null;

        try
        {
            java.io.File file = handle.file();
            raf = new RandomAccessFile(file, "rw");
            FileChannel channel = raf.getChannel();
            lock = channel.lock();

            JSONObject store = readStore();

            if (store == null)
            {
                store = seedStore();
            }

            purgeExpiredOrders(store);

            T result = body.apply(store);

            writeStore(store);

            return result;
        }
        catch (Exception e)
        {
            if (Log.ERROR) Log.error("Local market operation failed: " + e.getMessage());
            return null;
        }
        finally
        {
            try { if (lock != null) lock.release(); } catch (Exception ignored) {}
            try { if (raf != null) raf.close(); } catch (Exception ignored) {}
        }
    }

    /**
     * First run: hand the offline account the ten free-play apartments so the building
     * door codes (001–010 → apartments A1–A10) work out of the box, plus a starting ru
     * balance so the market is immediately usable — like sandbox grants everything else
     * for free.
     */
    private static final int SEED_RU = 10000;

    private static JSONObject seedStore()
    {
        JSONObject store = new JSONObject();
        store.put("version", 1);
        store.put("accounts", new JSONObject());

        JSONObject account = newAccount();
        JSONArray items = new JSONArray();

        for (int i = 1; i <= 10; i++)
        {
            JSONObject payload = new JSONObject();
            payload.put("c", "freeplay-apt-1-" + i);
            payload.put("l", "B1");
            payload.put("id", "A" + i);

            JSONObject item = new JSONObject();
            item.put("name", "realestate");
            item.put("payload", payload);
            item.put("amount", 1);

            items.put(item);
        }

        // Starting ru balance, stored the same way put_market_ru stores it.
        JSONObject ru = new JSONObject();
        ru.put("name", RU);
        ru.put("payload", new JSONObject());
        ru.put("amount", SEED_RU);
        items.put(ru);

        account.put("items", items);
        account.put("orders", new JSONArray());

        store.getJSONObject("accounts").put(ServerConstants.Online.OFFLINE_ACCOUNT, account);

        if (Log.INFO) Log.info("Local market: seeded the offline account with the free-play apartments and a starting ru balance");

        return store;
    }

    private static JSONObject newAccount()
    {
        JSONObject account = new JSONObject();
        account.put("items", new JSONArray());
        account.put("orders", new JSONArray());
        return account;
    }

    private static JSONObject accountOf(JSONObject store, String owner, boolean create)
    {
        JSONObject accounts = store.optJSONObject("accounts");

        if (accounts == null)
        {
            accounts = new JSONObject();
            store.put("accounts", accounts);
        }

        JSONObject account = accounts.optJSONObject(owner);

        if (account == null && create)
        {
            account = newAccount();
            accounts.put(owner, account);
        }

        return account;
    }

    // ---------------------------------------------------------------------
    // items
    // ---------------------------------------------------------------------

    private static JSONObject findItem(JSONObject account, String key)
    {
        JSONArray items = account.optJSONArray("items");

        if (items == null)
        {
            return null;
        }

        for (int i = 0; i < items.length(); i++)
        {
            JSONObject item = items.optJSONObject(i);

            if (item == null)
            {
                continue;
            }

            if (itemKey(item.optString("name"), item.optJSONObject("payload")).equals(key))
            {
                return item;
            }
        }

        return null;
    }

    /**
     * org.json (20180130) JSONArray has no remove(Object); only remove(int). The callers
     * here pass an element they just obtained from the same array, so match by identity
     * and drop it by index.
     */
    private static void removeEntry(JSONArray arr, JSONObject target)
    {
        if (arr == null || target == null)
        {
            return;
        }

        for (int i = arr.length() - 1; i >= 0; i--)
        {
            if (arr.opt(i) == target)
            {
                arr.remove(i);
            }
        }
    }

    private static void addItem(JSONObject account, String name, JSONObject payload, int amount)
    {
        if (amount == 0)
        {
            return;
        }

        JSONArray items = account.optJSONArray("items");

        if (items == null)
        {
            items = new JSONArray();
            account.put("items", items);
        }

        String key = itemKey(name, payload);
        JSONObject existing = findItem(account, key);

        if (existing != null)
        {
            existing.put("amount", existing.optInt("amount") + amount);

            if (existing.optInt("amount") <= 0)
            {
                removeEntry(items, existing);
            }

            return;
        }

        if (amount < 0)
        {
            // Nothing to withdraw.
            return;
        }

        JSONObject item = new JSONObject();
        item.put("name", name);
        item.put("payload", payload != null ? payload : new JSONObject());
        item.put("amount", amount);
        items.put(item);
    }

    private static List<MarketItemEntry> entriesOf(JSONObject account)
    {
        List<MarketItemEntry> entries = new ArrayList<>();

        JSONArray items = account.optJSONArray("items");

        if (items == null)
        {
            return entries;
        }

        for (int i = 0; i < items.length(); i++)
        {
            JSONObject item = items.optJSONObject(i);

            if (item == null)
            {
                continue;
            }

            int amount = item.optInt("amount");

            if (amount <= 0)
            {
                continue;
            }

            entries.add(new MarketItemEntry(
                item.optString("name"),
                amount,
                item.optJSONObject("payload")
            ));
        }

        return entries;
    }

    @Override
    public void getMarketItems(String market, LoginService.AccessToken token,
        GetMarketItemsCallback callback)
    {
        List<MarketItemEntry> entries = withStore(store ->
        {
            JSONObject account = accountOf(store, ownerOf(token), false);
            return account != null ? entriesOf(account) : new ArrayList<MarketItemEntry>();
        });

        callback.complete(null, Request.Result.success,
            entries != null ? entries : new ArrayList<>());
    }

    @Override
    public void getMarketItem(String market, String name, JSONObject payload,
        LoginService.AccessToken token, GetMarketItemCallback callback)
    {
        Integer amount = withStore(store ->
        {
            JSONObject account = accountOf(store, ownerOf(token), false);

            if (account == null)
            {
                return 0;
            }

            JSONObject item = findItem(account, itemKey(name, payload));
            return item != null ? item.optInt("amount") : 0;
        });

        callback.complete(null, Request.Result.success, amount != null ? amount : 0);
    }

    @Override
    public void updateMarketItems(String market, List<MarketItemEntry> entries,
        LoginService.AccessToken token, UpdateMarketItemsCallback callback)
    {
        Boolean ok = withStore(store ->
        {
            JSONObject account = accountOf(store, ownerOf(token), true);

            // Validate first: no entry may drop below zero.
            for (MarketItemEntry entry : entries)
            {
                if (entry == null || entry.name == null)
                {
                    continue;
                }

                if (entry.amount >= 0)
                {
                    continue;
                }

                JSONObject existing = findItem(account, itemKey(entry.name, entry.payload));
                int have = existing != null ? existing.optInt("amount") : 0;

                if (have + entry.amount < 0)
                {
                    return false;
                }
            }

            for (MarketItemEntry entry : entries)
            {
                if (entry == null || entry.name == null)
                {
                    continue;
                }

                addItem(account, entry.name, entry.payload, entry.amount);
            }

            return true;
        });

        callback.complete(null,
            Boolean.TRUE.equals(ok) ? Request.Result.success : Request.Result.failed);
    }

    @Override
    public void updateMarketItem(String market, String name, JSONObject payload, int amount,
        LoginService.AccessToken token, UpdateMarketItemsCallback callback)
    {
        List<MarketItemEntry> entries = new ArrayList<>();
        entries.add(new MarketItemEntry(name, amount, payload));
        updateMarketItems(market, entries, token, callback);
    }

    // ---------------------------------------------------------------------
    // orders
    // ---------------------------------------------------------------------

    private static JSONObject orderToJson(MarketOrderEntry order)
    {
        JSONObject json = new JSONObject();
        json.put("order_id", order.orderId);
        json.put("owner_id", order.ownerId);
        json.put("give_item", order.giveItem);
        json.put("take_item", order.takeItem);
        json.put("give_amount", order.giveAmount);
        json.put("take_amount", order.takeAmount);
        json.put("available", order.available);
        json.put("give_payload", order.givePayload != null ? order.givePayload : new JSONObject());
        json.put("take_payload", order.takePayload != null ? order.takePayload : new JSONObject());
        json.put("payload", order.orderPayload != null ? order.orderPayload : new JSONObject());
        json.put("time", order.time != null ? order.time.getTime() : System.currentTimeMillis());
        json.put("deadline", order.deadline != null ? order.deadline.getTime() : System.currentTimeMillis());
        return json;
    }

    /**
     * Wire format shared with the client-side market proxy (see the offline market
     * handlers in PlayerHandlers): a JSON array of orders with the field names above.
     */
    public static JSONArray encodeOrders(List<MarketOrderEntry> orders)
    {
        JSONArray arr = new JSONArray();

        if (orders != null)
        {
            for (MarketOrderEntry order : orders)
            {
                arr.put(orderToJson(order));
            }
        }

        return arr;
    }

    /**
     * Wire format shared with the client-side market proxy: a JSON array of market items.
     */
    public static JSONArray encodeItems(List<MarketItemEntry> items)
    {
        JSONArray arr = new JSONArray();

        if (items != null)
        {
            for (MarketItemEntry item : items)
            {
                JSONObject json = new JSONObject();
                json.put("name", item.name);
                json.put("amount", item.amount);
                json.put("payload", item.payload != null ? item.payload : new JSONObject());
                arr.put(json);
            }
        }

        return arr;
    }

    private static MarketOrderEntry jsonToOrder(JSONObject json)
    {
        MarketOrderEntry order = new MarketOrderEntry();
        order.orderId = json.optString("order_id");
        order.ownerId = json.optString("owner_id");
        order.giveItem = json.optString("give_item");
        order.takeItem = json.optString("take_item");
        order.giveAmount = json.optInt("give_amount");
        order.takeAmount = json.optInt("take_amount");
        order.available = json.optInt("available");
        order.givePayload = json.optJSONObject("give_payload");
        order.takePayload = json.optJSONObject("take_payload");
        order.orderPayload = json.optJSONObject("payload");
        order.time = new Date(json.optLong("time"));
        order.deadline = new Date(json.optLong("deadline"));
        return order;
    }

    private static JSONObject findOrderRaw(JSONObject store, String orderId)
    {
        JSONObject accounts = store.optJSONObject("accounts");

        if (accounts == null)
        {
            return null;
        }

        for (Object keyObj : accounts.keySet())
        {
            String owner = (String) keyObj;
            JSONObject account = accounts.optJSONObject(owner);

            if (account == null)
            {
                continue;
            }

            JSONArray orders = account.optJSONArray("orders");

            if (orders == null)
            {
                continue;
            }

            for (int i = 0; i < orders.length(); i++)
            {
                JSONObject order = orders.optJSONObject(i);

                if (order != null && orderId.equals(order.optString("order_id")))
                {
                    return order;
                }
            }
        }

        return null;
    }

    /**
     * Drops expired orders and returns their escrow to the owners. Runs on every load.
     */
    private static void purgeExpiredOrders(JSONObject store)
    {
        long now = System.currentTimeMillis();

        JSONObject accounts = store.optJSONObject("accounts");

        if (accounts == null)
        {
            return;
        }

        for (Object keyObj : accounts.keySet())
        {
            String owner = (String) keyObj;
            JSONObject account = accounts.optJSONObject(owner);

            if (account == null)
            {
                continue;
            }

            JSONArray orders = account.optJSONArray("orders");

            if (orders == null)
            {
                continue;
            }

            List<JSONObject> expired = new ArrayList<>();

            for (int i = 0; i < orders.length(); i++)
            {
                JSONObject order = orders.optJSONObject(i);

                if (order != null && order.optLong("deadline") <= now)
                {
                    expired.add(order);
                }
            }

            for (JSONObject order : expired)
            {
                removeEntry(orders, order);

                // Return the escrow.
                addItem(account, order.optString("give_item"), order.optJSONObject("give_payload"),
                    order.optInt("give_amount") * order.optInt("available"));
            }
        }
    }

    @Override
    public void getMarketSettings(String market, LoginService.AccessToken token,
        GetMarketSettingsCallback callback)
    {
        JSONObject settings = new JSONObject();

        try
        {
            // Sandbox-friendly defaults: no fee, generous caps, two-week orders.
            settings.put("fee", 0);
            settings.put("fee-minimum", 0);
            settings.put("max-price", 50000);
            settings.put("max-apt-price", 1000000);
            settings.put("deadline", 1209600);
            settings.put("max-orders-price", 200000);
            settings.put("max-orders", 20);
        }
        catch (Exception ignored)
        {
        }

        callback.complete(null, Request.Result.success, settings);
    }

    @Override
    public void postOrder(String market, String giveItem, int giveAmount, JSONObject givePayload,
        String takeItem, int takeAmount, JSONObject takePayload, int available,
        JSONObject orderPayload, Date deadline, LoginService.AccessToken token,
        PostOrderCallback callback)
    {
        String owner = ownerOf(token);

        String result = withStore(store ->
        {
            JSONObject account = accountOf(store, owner, true);

            // Escrow: the items must actually be there.
            JSONObject existing = findItem(account, itemKey(giveItem, givePayload));
            int have = existing != null ? existing.optInt("amount") : 0;

            if (have < giveAmount * available)
            {
                return null;
            }

            addItem(account, giveItem, givePayload, -(giveAmount * available));

            MarketOrderEntry order = new MarketOrderEntry();
            order.orderId = UUID.randomUUID().toString();
            order.ownerId = owner;
            order.giveItem = giveItem;
            order.takeItem = takeItem;
            order.giveAmount = giveAmount;
            order.takeAmount = takeAmount;
            order.givePayload = givePayload != null ? givePayload : new JSONObject();
            order.takePayload = takePayload != null ? takePayload : new JSONObject();
            order.available = available;
            order.orderPayload = orderPayload != null ? orderPayload : new JSONObject();
            order.time = new Date();
            order.deadline = deadline != null ? deadline :
                new Date(System.currentTimeMillis() + 1209600L * 1000L);

            JSONArray orders = account.optJSONArray("orders");

            if (orders == null)
            {
                orders = new JSONArray();
                account.put("orders", orders);
            }

            orders.put(orderToJson(order));

            return order.orderId;
        });

        if (result == null)
        {
            callback.complete(null, Request.Result.failed, null, false);
            return;
        }

        callback.complete(null, Request.Result.success, result, false);
    }

    @Override
    public void fulfillOrder(String market, String orderId, int amount,
        LoginService.AccessToken token, PostOrderCallback callback)
    {
        String buyer = ownerOf(token);

        Boolean ok = withStore(store ->
        {
            JSONObject raw = findOrderRaw(store, orderId);

            if (raw == null || raw.optInt("available") <= 0)
            {
                return false;
            }

            if (amount <= 0 || amount > raw.optInt("available"))
            {
                return false;
            }

            MarketOrderEntry order = jsonToOrder(raw);

            if (order.deadline != null && order.deadline.getTime() <= System.currentTimeMillis())
            {
                return false;
            }

            String seller = order.ownerId;

            JSONObject accounts = store.optJSONObject("accounts");
            JSONObject sellerAccount = accountOf(store, seller, true);
            JSONObject buyerAccount = accountOf(store, buyer, true);

            // The buyer pays out of the market ru balance.
            JSONObject buyerRu = findItem(buyerAccount, itemKey(RU, null));
            int buyerRuHave = buyerRu != null ? buyerRu.optInt("amount") : 0;
            int price = order.takeAmount * amount;

            if (!RU.equals(order.takeItem) || buyerRuHave < price)
            {
                return false;
            }

            addItem(buyerAccount, RU, null, -price);
            addItem(sellerAccount, RU, null, price);

            // The escrowed items travel to the buyer.
            addItem(buyerAccount, order.giveItem, order.givePayload, order.giveAmount * amount);

            // Shrink the order; a fully filled one goes away.
            raw.put("available", raw.optInt("available") - amount);

            if (raw.optInt("available") <= 0)
            {
                JSONObject accountsAll = store.optJSONObject("accounts");

                for (Object keyObj : accountsAll.keySet())
                {
                    JSONObject account = accountsAll.optJSONObject((String) keyObj);

                    if (account == null)
                    {
                        continue;
                    }

                    JSONArray orders = account.optJSONArray("orders");

                    if (orders == null)
                    {
                        continue;
                    }

                    for (int i = 0; i < orders.length(); i++)
                    {
                        JSONObject candidate = orders.optJSONObject(i);

                        if (candidate != null && orderId.equals(candidate.optString("order_id")))
                        {
                            removeEntry(orders, candidate);
                            break;
                        }
                    }
                }
            }

            return true;
        });

        if (!Boolean.TRUE.equals(ok))
        {
            callback.complete(null, Request.Result.failed, orderId, false);
            return;
        }

        callback.complete(null, Request.Result.success, orderId, true);
    }

    @Override
    public void deleteOrder(String market, String orderId, LoginService.AccessToken token,
        DeleteOrderCallback callback)
    {
        Boolean ok = withStore(store ->
        {
            JSONObject raw = findOrderRaw(store, orderId);

            if (raw == null)
            {
                return false;
            }

            String owner = raw.optString("owner_id");
            JSONObject account = accountOf(store, owner, true);

            // Return the escrow.
            addItem(account, raw.optString("give_item"), raw.optJSONObject("give_payload"),
                raw.optInt("give_amount") * raw.optInt("available"));

            JSONObject accounts = store.optJSONObject("accounts");

            for (Object keyObj : accounts.keySet())
            {
                JSONObject candidate = accounts.optJSONObject((String) keyObj);

                if (candidate == null)
                {
                    continue;
                }

                JSONArray orders = candidate.optJSONArray("orders");

                if (orders == null)
                {
                    continue;
                }

                for (int i = 0; i < orders.length(); i++)
                {
                    JSONObject order = orders.optJSONObject(i);

                    if (order != null && orderId.equals(order.optString("order_id")))
                    {
                        removeEntry(orders, order);
                        break;
                    }
                }
            }

            return true;
        });

        callback.complete(null,
            Boolean.TRUE.equals(ok) ? Request.Result.success : Request.Result.notFound);
    }

    @Override
    public void getOrder(String market, String orderId, LoginService.AccessToken token,
        GetMarketOrderCallback callback)
    {
        MarketOrderEntry order = withStore(store ->
        {
            JSONObject raw = findOrderRaw(store, orderId);

            if (raw == null || raw.optInt("available") <= 0)
            {
                return null;
            }

            return jsonToOrder(raw);
        });

        if (order == null)
        {
            callback.complete(null, Request.Result.notFound, null);
            return;
        }

        callback.complete(null, Request.Result.success, order);
    }

    @Override
    public void listMyOrders(String market, LoginService.AccessToken token,
        ListMarketOrdersCallback callback)
    {
        String owner = ownerOf(token);

        List<MarketOrderEntry> entries = withStore(store ->
        {
            List<MarketOrderEntry> out = new ArrayList<>();

            JSONObject account = accountOf(store, owner, false);

            if (account == null)
            {
                return out;
            }

            JSONArray orders = account.optJSONArray("orders");

            if (orders == null)
            {
                return out;
            }

            for (int i = 0; i < orders.length(); i++)
            {
                JSONObject raw = orders.optJSONObject(i);

                if (raw != null && raw.optInt("available") > 0)
                {
                    out.add(jsonToOrder(raw));
                }
            }

            return out;
        });

        callback.complete(null, Request.Result.success,
            entries != null ? entries : new ArrayList<>());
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
        List<MarketOrderEntry> entries = withStore(store ->
        {
            List<MarketOrderEntry> out = new ArrayList<>();

            JSONObject accounts = store.optJSONObject("accounts");

            if (accounts == null)
            {
                return out;
            }

            String givePayloadKey = giveItemPayloadFilter != null ?
                canonicalPayload(giveItemPayloadFilter) : null;
            String takePayloadKey = takePayloadFilter != null ?
                canonicalPayload(takePayloadFilter) : null;

            for (Object keyObj : accounts.keySet())
            {
                String owner = (String) keyObj;

                if (accountFilter != null && !accountFilter.equals(owner))
                {
                    continue;
                }

                JSONObject account = accounts.optJSONObject(owner);

                if (account == null)
                {
                    continue;
                }

                JSONArray orders = account.optJSONArray("orders");

                if (orders == null)
                {
                    continue;
                }

                for (int i = 0; i < orders.length(); i++)
                {
                    JSONObject raw = orders.optJSONObject(i);

                    if (raw == null || raw.optInt("available") <= 0)
                    {
                        continue;
                    }

                    MarketOrderEntry entry = jsonToOrder(raw);

                    if (giveItemFilter != null && !giveItemFilter.equals(entry.giveItem))
                    {
                        continue;
                    }

                    if (givePayloadKey != null && !givePayloadKey.equals(canonicalPayload(entry.givePayload)))
                    {
                        continue;
                    }

                    if (takeItem != null && !takeItem.equals(entry.takeItem))
                    {
                        continue;
                    }

                    if (takePayloadKey != null && !takePayloadKey.equals(canonicalPayload(entry.takePayload)))
                    {
                        continue;
                    }

                    if (giveAmountComparison != ListOrderComparison.none &&
                        !compare(entry.giveAmount, giveAmountValue, giveAmountComparison))
                    {
                        continue;
                    }

                    if (takeAmountComparison != ListOrderComparison.none &&
                        !compare(entry.takeAmount, takeAmountValue, takeAmountComparison))
                    {
                        continue;
                    }

                    out.add(entry);
                }
            }

            // Newest first by default, like the platform listing.
            out.sort((a, b) -> Long.compare(
                b.time != null ? b.time.getTime() : 0,
                a.time != null ? a.time.getTime() : 0));

            if (order == MarkerEntriesOrder.takeAmountDesc)
            {
                out.sort((a, b) -> Integer.compare(b.takeAmount, a.takeAmount));
            }
            else if (order == MarkerEntriesOrder.takeAmountAsc)
            {
                out.sort((a, b) -> Integer.compare(a.takeAmount, b.takeAmount));
            }
            else if (order == MarkerEntriesOrder.giveAmountDesc)
            {
                out.sort((a, b) -> Integer.compare(b.giveAmount, a.giveAmount));
            }
            else if (order == MarkerEntriesOrder.giveAmountAsc)
            {
                out.sort((a, b) -> Integer.compare(a.giveAmount, b.giveAmount));
            }

            if (offset > 0)
            {
                if (offset >= out.size())
                {
                    return new ArrayList<MarketOrderEntry>();
                }

                out = new ArrayList<>(out.subList(offset, out.size()));
            }

            if (limit > 0 && out.size() > limit)
            {
                out = new ArrayList<>(out.subList(0, limit));
            }

            return out;
        });

        callback.complete(null, Request.Result.success,
            entries != null ? entries : new ArrayList<>());
    }

    private static boolean compare(int value, int target, ListOrderComparison comparison)
    {
        switch (comparison)
        {
            case more:
                return value > target;
            case less:
                return value < target;
            case equal:
                return value == target;
            case less_or_equal:
                return value <= target;
            case more_or_equal:
                return value >= target;
            default:
                return true;
        }
    }
}