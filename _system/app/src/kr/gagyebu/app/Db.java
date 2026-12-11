package kr.gagyebu.app;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * 가계부 저장소 (폰 안 SQLite). 화면(Bridge)·알림 읽기(NotiListener)·구글 시트 공유(Sync)가 같이 쓴다.
 * 공유를 위해 내역마다 고유번호(uid)가 있고, 고친 내역은 dirty=1, 지운 내역은 deleted=1로 남겨 상대 폰에도 전해지게 한다.
 */
public class Db extends SQLiteOpenHelper {
    private static Db inst;
    private static final long DUP_WINDOW = 60 * 60 * 1000L;     // 같은 금액 알림을 다른 앱이 1시간 안에 또 보내면 같은 결제로 본다 (v1.8, 10분 → 1시간)
    private static final long ITEM_WINDOW = 10 * 60 * 1000L;    // 금액 없는 품목 알림을 붙일 내역을 찾는 범위 (v2.3)
    private static final long ITEM_NEAR = 3 * 60 * 1000L;       // 이 안이면 가게 이름이 달라도 같은 결제로 본다
    private static final int LOG_KEEP = 150;
    static final String[] METHODS = {"카드", "현금", "계좌이체", "간편결제"};
    static final String[] CSV_HEAD = {"날짜", "시간", "구분", "분류", "금액", "결제수단", "내용", "사용자"};
    static final String[] SYNC_FIELDS = {"uid", "date", "time", "kind", "category", "method", "memo", "who"};
    private static final String[] CAT_OUT = {"식비", "카페·간식", "교통", "주거·관리비", "통신", "생활용품", "의료·건강", "교육",
            "문화·여가", "의류·미용", "경조사", "보험", "저축·투자", "기타", "미분류"};
    private static final String[] CAT_IN = {"월급", "상여", "용돈", "이자·배당", "결제취소", "기타수입"};

    public static synchronized Db get(Context c) {
        if (inst == null) inst = new Db(c.getApplicationContext());
        return inst;
    }

    private Db(Context c) {
        super(c, "ledger.db", null, 5);
    }

    @Override
    public void onCreate(SQLiteDatabase d) {
        d.execSQL("CREATE TABLE entries (id INTEGER PRIMARY KEY AUTOINCREMENT, date TEXT NOT NULL, time TEXT NOT NULL DEFAULT '',"
                + " kind TEXT NOT NULL, category TEXT NOT NULL DEFAULT '', amount INTEGER NOT NULL,"
                + " method TEXT NOT NULL DEFAULT '', memo TEXT NOT NULL DEFAULT '', who TEXT NOT NULL DEFAULT '',"
                + " source TEXT NOT NULL DEFAULT '', raw TEXT NOT NULL DEFAULT '', auto INTEGER NOT NULL DEFAULT 0,"
                + " created INTEGER NOT NULL, updated INTEGER NOT NULL,"
                + " uid TEXT NOT NULL DEFAULT '', dirty INTEGER NOT NULL DEFAULT 1, deleted INTEGER NOT NULL DEFAULT 0,"
                + " rawdirty INTEGER NOT NULL DEFAULT 0)");
        d.execSQL(ALIAS_SQL);
        d.execSQL(METHOD_SQL);
        d.execSQL("CREATE INDEX idx_entries_date ON entries(date)");
        d.execSQL("CREATE INDEX idx_entries_uid ON entries(uid)");
        d.execSQL("CREATE TABLE categories (id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL, name TEXT NOT NULL,"
                + " sort INTEGER NOT NULL DEFAULT 0, UNIQUE(kind, name))");
        d.execSQL("CREATE TABLE settings (key TEXT PRIMARY KEY, value TEXT NOT NULL)");
        d.execSQL("CREATE TABLE rules (merchant TEXT PRIMARY KEY, category TEXT NOT NULL)");
        d.execSQL("CREATE TABLE notilog (id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL, label TEXT, title TEXT,"
                + " text TEXT, result TEXT, hash TEXT UNIQUE)");
        for (int i = 0; i < CAT_OUT.length; i++) d.execSQL("INSERT INTO categories(kind,name,sort) VALUES ('out',?,?)", new Object[]{CAT_OUT[i], i});
        for (int i = 0; i < CAT_IN.length; i++) d.execSQL("INSERT INTO categories(kind,name,sort) VALUES ('in',?,?)", new Object[]{CAT_IN[i], i});
    }

    @Override
    public void onUpgrade(SQLiteDatabase d, int from, int to) {
        if (from < 2) {     // v1.0 → v1.1: 구글 시트 공유용 열 추가
            d.execSQL("ALTER TABLE entries ADD COLUMN uid TEXT NOT NULL DEFAULT ''");
            d.execSQL("ALTER TABLE entries ADD COLUMN dirty INTEGER NOT NULL DEFAULT 1");
            d.execSQL("ALTER TABLE entries ADD COLUMN deleted INTEGER NOT NULL DEFAULT 0");
            d.execSQL("UPDATE entries SET uid=lower(hex(randomblob(16))), dirty=1");
            d.execSQL("CREATE INDEX IF NOT EXISTS idx_entries_uid ON entries(uid)");
        }
        if (from < 3) {     // v2.1: 이미 적힌 자동 기록의 '카드'·'계좌이체'를 받은 알림 원본으로 카드사·은행 이름으로 바꾼다
            long now = System.currentTimeMillis();
            List<Object[]> fix = new ArrayList<>();
            try (Cursor c = d.rawQuery("SELECT id, method, raw FROM entries WHERE deleted=0 AND auto=1 AND method IN ('카드','계좌이체') AND raw<>''", null)) {
                while (c.moveToNext()) {
                    String who = Parser.issuerFromRaw(c.getString(2), "카드".equals(c.getString(1)));
                    if (!who.isEmpty()) fix.add(new Object[]{who, now, c.getLong(0)});
                }
            }
            for (Object[] f : fix) d.execSQL("UPDATE entries SET method=?, updated=?, dirty=1 WHERE id=?", f);
        }
        if (from < 4) {     // v2.5: 받은 알림 공유(rawdirty), 고친 이름 기억(aliases), 인터넷 쇼핑 분류
            d.execSQL("ALTER TABLE entries ADD COLUMN rawdirty INTEGER NOT NULL DEFAULT 0");
            d.execSQL(ALIAS_SQL);
            // 이 폰이 받은 알림 원본을 모두 시트로 올려 상대 폰에서도 보이게 한다
            d.execSQL("UPDATE entries SET rawdirty=1 WHERE raw<>'' AND source<>'공유'");
            long now = System.currentTimeMillis();
            // 지금까지 사용자가 이름을 고쳐 둔 자동 기록을 기억해 둔다 (다음 달 같은 결제에 같은 이름·분류)
            java.util.Set<Long> renamed = new java.util.HashSet<>();
            List<Object[]> al = new ArrayList<>();
            try (Cursor c = d.rawQuery("SELECT id, raw, memo, category FROM entries WHERE deleted=0 AND auto=1 AND kind='out' AND raw<>'' ORDER BY id", null)) {
                while (c.moveToNext()) {
                    Parser.Result r = Parser.parseRaw(c.getString(1));
                    String memo = c.getString(2) == null ? "" : c.getString(2);
                    if (r == null || !r.kind.equals("out") || memo.isEmpty() || memo.equals(r.merchant)) continue;
                    renamed.add(c.getLong(0));
                    al.add(new Object[]{r.merchant, r.amount, memo, c.getString(3) == null ? "" : c.getString(3)});
                }
            }
            for (Object[] a : al) d.execSQL("INSERT OR REPLACE INTO aliases(merchant, amount, memo, category) VALUES (?,?,?,?)", a);
            // 이미 적힌 내역도 아내 국민카드·네이버쇼핑은 '인터넷 쇼핑'으로 (사용자가 이름을 고쳐 둔 내역은 그대로)
            List<Long> ids = new ArrayList<>();
            try (Cursor c = d.rawQuery("SELECT id, who, method, memo, category FROM entries WHERE deleted=0 AND kind='out'", null)) {
                while (c.moveToNext()) {
                    if (renamed.contains(c.getLong(0)) || !forced(c.getString(1), c.getString(2), c.getString(3))) continue;
                    if (!SHOP_KEY.equals(catKey(c.getString(4)))) ids.add(c.getLong(0));
                }
            }
            if (!ids.isEmpty()) {
                String shop = shopCategory(d);
                for (Long id : ids) d.execSQL("UPDATE entries SET category=?, updated=?, dirty=1 WHERE id=?", new Object[]{shop, now, id});
            }
        }
        if (from < 5) {     // v2.6: 고친 결제수단 기억(methodmap). 지금까지 카드사·은행 이름으로 고쳐 둔 자동 기록도 기억한다
            d.execSQL(METHOD_SQL);
            List<Object[]> mm = new ArrayList<>();
            try (Cursor c = d.rawQuery("SELECT raw, method FROM entries WHERE deleted=0 AND auto=1 AND raw<>'' ORDER BY id", null)) {
                while (c.moveToNext()) {
                    String method = c.getString(1) == null ? "" : c.getString(1);
                    // 뭉뚱그린 이름('카드' 등)은 옛 버전이 적은 것일 수 있어 건너뛴다. 앞으로 고치는 것은 그대로 기억한다
                    if (method.isEmpty() || java.util.Arrays.asList(METHODS).contains(method)) continue;
                    Parser.Result r = Parser.parseRaw(c.getString(0));
                    String key = Parser.rawKey(c.getString(0));
                    if (r == null || key == null || method.equals(r.method)) continue;
                    mm.add(new Object[]{key, r.method, method});
                }
            }
            for (Object[] m : mm) d.execSQL("INSERT OR REPLACE INTO methodmap(src, parsed, method) VALUES (?,?,?)", m);
        }
    }

    // ───────────── 고친 결제수단 기억 (v2.6) ─────────────
    private static final String METHOD_SQL = "CREATE TABLE IF NOT EXISTS methodmap (src TEXT NOT NULL, parsed TEXT NOT NULL,"
            + " method TEXT NOT NULL, PRIMARY KEY(src, parsed))";

    /** 같은 출처·같은 해석의 알림에 사용자가 전에 정해 둔 결제수단. 없으면 null */
    private static String mappedMethod(SQLiteDatabase d, String src, String parsed) {
        try (Cursor c = d.rawQuery("SELECT method FROM methodmap WHERE src=? AND parsed=?", new String[]{src, parsed})) {
            return c.moveToFirst() ? c.getString(0) : null;
        }
    }

    /**
     * 자동 기록의 결제수단을 사용자가 고쳤으면 (알림 출처 + 앱이 읽은 결제수단 → 고친 결제수단)을 기억해, 같은 알림은 다음부터 그 카드로 적는다.
     * 앱이 읽은 결제수단으로 되돌리면 기억을 지운다. 알림이 여럿 합쳐진 내역은 다루지 않는다.
     */
    private static void learnMethod(SQLiteDatabase d, String where, String arg) {
        String raw, method;
        try (Cursor c = d.rawQuery("SELECT raw, method FROM entries WHERE deleted=0 AND auto=1 AND raw<>'' AND " + where, new String[]{arg})) {
            if (!c.moveToFirst()) return;
            raw = c.getString(0);
            method = c.getString(1) == null ? "" : c.getString(1);
        }
        Parser.Result r = Parser.parseRaw(raw);
        String key = Parser.rawKey(raw);
        if (r == null || key == null || method.isEmpty()) return;
        if (method.equals(r.method))
            d.execSQL("DELETE FROM methodmap WHERE src=? AND parsed=?", new Object[]{key, r.method});
        else
            d.execSQL("INSERT OR REPLACE INTO methodmap(src, parsed, method) VALUES (?,?,?)", new Object[]{key, r.method, method});
    }

    // ───────────── 정해 둔 분류 · 고친 이름 기억 (v2.5) ─────────────
    private static final String ALIAS_SQL = "CREATE TABLE IF NOT EXISTS aliases (merchant TEXT NOT NULL, amount INTEGER NOT NULL,"
            + " memo TEXT NOT NULL, category TEXT NOT NULL DEFAULT '', PRIMARY KEY(merchant, amount))";
    private static final String SHOP_NAME = "인터넷 쇼핑", SHOP_KEY = "인터넷쇼핑";

    private static String catKey(String name) {
        return name == null ? "" : name.replaceAll("\\s", "");
    }

    /** 아내가 국민카드로 결제했거나 구매처가 네이버쇼핑이면 분류는 언제나 '인터넷 쇼핑' (2026-12-11 사용자 지정) */
    static boolean forced(String who, String method, String memo) {
        return Parser.isWifeKbCard(who, method) || Parser.isNaverShopping(memo);
    }

    /** '인터넷 쇼핑' 분류의 이름. 목록에 띄어쓰기만 다른 이름('인터넷쇼핑')이 있으면 그것을 쓰고, 없으면 목록에 넣는다 */
    private static String shopCategory(SQLiteDatabase d) {
        try (Cursor c = d.rawQuery("SELECT name FROM categories WHERE kind='out' ORDER BY sort, id", null)) {
            while (c.moveToNext()) if (SHOP_KEY.equals(catKey(c.getString(0)))) return c.getString(0);
        }
        d.execSQL("INSERT OR IGNORE INTO categories(kind,name,sort) VALUES ('out',?,(SELECT COALESCE(MAX(sort),0)+1 FROM categories WHERE kind='out'))",
                new Object[]{SHOP_NAME});
        // 분류 목록이 바뀌었으니 상대 폰에도 전한다
        d.execSQL("INSERT OR REPLACE INTO settings(key,value) VALUES ('cat_updated',?)", new Object[]{String.valueOf(System.currentTimeMillis())});
        d.execSQL("INSERT OR REPLACE INTO settings(key,value) VALUES ('cat_dirty','1')");
        return SHOP_NAME;
    }

    /** 기억해 둔 이름: 알림의 사용처·금액이 같은 결제를 사용자가 전에 고쳐 둔 {이름, 분류}. 없으면 null */
    private static String[] alias(SQLiteDatabase d, String merchant, long amount) {
        try (Cursor c = d.rawQuery("SELECT memo, category FROM aliases WHERE merchant=? AND amount=?", new String[]{merchant, String.valueOf(amount)})) {
            return c.moveToFirst() ? new String[]{c.getString(0), c.getString(1)} : null;
        }
    }

    /**
     * 자동 기록의 이름을 사용자가 고쳤으면 (알림의 사용처·금액 → 고친 이름·분류)를 기억한다. 매달 같은 금액으로 나가는 결제(정수기 등)가
     * 다음에도 같은 이름·분류로 적히게 하려는 것. 알림의 이름으로 되돌리면 기억을 지운다. 알림이 여럿 합쳐진 내역은 다루지 않는다.
     */
    private static void learnAlias(SQLiteDatabase d, String where, String arg) {
        String raw, memo, cat;
        try (Cursor c = d.rawQuery("SELECT raw, memo, category FROM entries WHERE deleted=0 AND auto=1 AND kind='out' AND raw<>'' AND " + where, new String[]{arg})) {
            if (!c.moveToFirst()) return;
            raw = c.getString(0);
            memo = c.getString(1) == null ? "" : c.getString(1);
            cat = c.getString(2) == null ? "" : c.getString(2);
        }
        Parser.Result r = Parser.parseRaw(raw);
        if (r == null || !r.kind.equals("out") || memo.isEmpty()) return;
        if (memo.equals(r.merchant))
            d.execSQL("DELETE FROM aliases WHERE merchant=? AND amount=?", new Object[]{r.merchant, r.amount});
        else
            d.execSQL("INSERT OR REPLACE INTO aliases(merchant, amount, memo, category) VALUES (?,?,?,?)", new Object[]{r.merchant, r.amount, memo, cat});
    }

    // ───────────── 도우미 ─────────────
    private static String fmt(String p, long ts) {
        return new SimpleDateFormat(p, Locale.KOREA).format(new Date(ts));
    }

    private static String newUid() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    private static JSONObject entry(Cursor c) throws JSONException {
        JSONObject o = new JSONObject();
        o.put("id", c.getLong(c.getColumnIndexOrThrow("id")));
        for (String k : new String[]{"date", "time", "kind", "category", "method", "memo", "who", "source", "raw"})
            o.put(k, c.getString(c.getColumnIndexOrThrow(k)));
        o.put("amount", c.getLong(c.getColumnIndexOrThrow("amount")));
        o.put("auto", c.getInt(c.getColumnIndexOrThrow("auto")));
        return o;
    }

    private JSONArray entries(String where, String[] args, String limit) throws JSONException {
        JSONArray out = new JSONArray();
        try (Cursor c = getReadableDatabase().query("entries", null, "deleted=0 AND (" + where + ")", args, null, null,
                "date DESC, time DESC, id DESC", limit)) {
            while (c.moveToNext()) out.put(entry(c));
        }
        return out;
    }

    public String setting(String key, String def) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT value FROM settings WHERE key=?", new String[]{key})) {
            return c.moveToFirst() ? c.getString(0) : def;
        }
    }

    /** 앱 안에서만 쓰는 값 저장 (검사 없음) */
    void put(String key, String value) {
        getWritableDatabase().execSQL("INSERT OR REPLACE INTO settings(key,value) VALUES (?,?)", new Object[]{key, value});
    }

    /** 화면에서 바꾸는 설정 */
    public synchronized void setSetting(String key, String value) {
        value = value == null ? "" : value.trim();
        if (key.equals("budget")) {
            value = value.replaceAll("[,\\s원]", "");
            if (value.isEmpty()) value = "0";
            if (!value.matches("\\d{1,12}")) throw new IllegalArgumentException("예산은 숫자로 입력해 주세요");
        } else if (key.equals("who")) {
            if (value.length() > 10) value = value.substring(0, 10);
        } else if (key.equals("sync_url")) {
            if (!value.isEmpty() && !value.matches("https://script\\.google\\.com/macros/s/[A-Za-z0-9_\\-]+/exec"))
                throw new IllegalArgumentException("주소는 https://script.google.com/macros/s/…/exec 꼴이어야 합니다");
            if (!value.equals(setting("sync_url", ""))) {
                // 시트가 바뀌면 처음부터 다시 맞춘다: 내 내역 전부 올리고, 시트 내역 전부 받는다
                put("sync_rev", "0");
                getWritableDatabase().execSQL("UPDATE entries SET dirty=1");
                getWritableDatabase().execSQL("UPDATE entries SET rawdirty=1 WHERE raw<>'' AND source<>'공유'");
                if (!setting("cat_updated", "0").equals("0")) put("cat_dirty", "1");
            }
        } else if (key.equals("sync_key")) {
            if (value.length() > 60) throw new IllegalArgumentException("암호가 너무 깁니다");
        } else {
            throw new IllegalArgumentException("알 수 없는 설정");
        }
        put(key, value);
    }

    static String normDate(String s) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(\\d{4})\\s*[-./]?\\s*(\\d{1,2})\\s*[-./]?\\s*(\\d{1,2})\\.?(?:\\s.*)?").matcher(s == null ? "" : s.trim());
        if (!m.matches()) throw new IllegalArgumentException("날짜를 알 수 없습니다: " + s);
        int y = Integer.parseInt(m.group(1)), mo = Integer.parseInt(m.group(2)), d = Integer.parseInt(m.group(3));
        java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.setLenient(false);
        cal.clear();
        cal.set(y, mo - 1, d);
        try {
            cal.getTimeInMillis();
        } catch (Exception e) {
            throw new IllegalArgumentException("없는 날짜입니다: " + s);
        }
        return String.format(Locale.US, "%04d-%02d-%02d", y, mo, d);
    }

    static long normAmount(String v) {
        String s = (v == null ? "" : v).replaceAll("[,\\s원₩]", "");
        if (s.matches("-?\\d{1,11}(\\.0+)?")) {
            long n = Math.abs((long) Double.parseDouble(s));
            if (n > 0) return n;
        }
        throw new IllegalArgumentException("금액을 알 수 없습니다: " + v);
    }

    static String normKind(String k) {
        if ("in".equals(k) || "수입".equals(k)) return "in";
        if ("out".equals(k) || "지출".equals(k)) return "out";
        throw new IllegalArgumentException("구분은 수입 또는 지출이어야 합니다");
    }

    private static String cut(String s, int n) {
        s = s == null ? "" : s.trim();
        return s.length() > n ? s.substring(0, n) : s;
    }

    // ───────────── 조회 ─────────────
    public JSONObject meta() throws JSONException {
        JSONObject o = new JSONObject();
        JSONObject cats = new JSONObject();
        cats.put("in", new JSONArray());
        cats.put("out", new JSONArray());
        try (Cursor c = getReadableDatabase().rawQuery("SELECT kind, name FROM categories ORDER BY sort, id", null)) {
            while (c.moveToNext()) cats.getJSONArray(c.getString(0)).put(c.getString(1));
        }
        o.put("categories", cats);
        o.put("methods", new JSONArray(METHODS));
        o.put("budget", Long.parseLong(setting("budget", "0")));
        o.put("who", setting("who", ""));
        o.put("sync_url", setting("sync_url", ""));
        o.put("sync_key", setting("sync_key", ""));
        o.put("sync_last", setting("sync_last", ""));
        try (Cursor c = getReadableDatabase().rawQuery("SELECT COUNT(*), COALESCE(SUM(dirty),0) FROM entries WHERE deleted=0 OR dirty=1", null)) {
            c.moveToFirst();
            o.put("pending", c.getLong(1));
        }
        try (Cursor c = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM entries WHERE deleted=0", null)) {
            c.moveToFirst();
            o.put("count", c.getLong(0));
        }
        return o;
    }

    public JSONArray month(String ym) throws JSONException {
        if (!ym.matches("\\d{4}-\\d{2}")) throw new IllegalArgumentException("월 형식이 잘못되었습니다");
        return entries("date LIKE ?", new String[]{ym + "-%"}, null);
    }

    public JSONArray search(String q) throws JSONException {
        q = q == null ? "" : q.trim();
        if (q.isEmpty()) return new JSONArray();
        String like = "%" + q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        return entries("memo LIKE ? ESCAPE '\\' OR category LIKE ? ESCAPE '\\' OR method LIKE ? ESCAPE '\\' OR who LIKE ? ESCAPE '\\'",
                new String[]{like, like, like, like}, "500");
    }

    public JSONObject year(String y) throws JSONException {
        if (!y.matches("\\d{4}")) throw new IllegalArgumentException("연도 형식이 잘못되었습니다");
        JSONArray months = new JSONArray();
        for (int m = 1; m <= 12; m++) {
            JSONObject o = new JSONObject();
            o.put("ym", String.format(Locale.US, "%s-%02d", y, m));
            o.put("in", 0);
            o.put("out", 0);
            months.put(o);
        }
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT substr(date,6,2), kind, SUM(amount) FROM entries WHERE deleted=0 AND date LIKE ? GROUP BY 1, 2", new String[]{y + "-%"})) {
            while (c.moveToNext()) months.getJSONObject(Integer.parseInt(c.getString(0)) - 1).put(c.getString(1), c.getLong(2));
        }
        JSONArray cats = new JSONArray();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT category, SUM(amount) s FROM entries WHERE deleted=0 AND date LIKE ? AND kind='out' GROUP BY category ORDER BY s DESC",
                new String[]{y + "-%"})) {
            while (c.moveToNext()) cats.put(new JSONArray().put(c.getString(0).isEmpty() ? "미분류" : c.getString(0)).put(c.getLong(1)));
        }
        JSONObject o = new JSONObject();
        o.put("year", y);
        o.put("months", months);
        o.put("categories", cats);
        return o;
    }

    // ───────────── 쓰기 ─────────────
    public synchronized long save(JSONObject b) throws JSONException {
        long now = System.currentTimeMillis();
        ContentValues v = new ContentValues();
        String kind = normKind(b.optString("kind"));
        String memo = cut(b.optString("memo"), 100), cat = cut(b.optString("category"), 30);
        v.put("date", normDate(b.optString("date")));
        v.put("kind", kind);
        v.put("category", cat);
        v.put("amount", normAmount(b.optString("amount")));
        v.put("method", cut(b.optString("method"), 20));
        v.put("memo", memo);
        v.put("updated", now);
        v.put("dirty", 1);
        SQLiteDatabase d = getWritableDatabase();
        long id = b.optLong("id", 0);
        if (id > 0) {
            if (d.update("entries", v, "id=? AND deleted=0", new String[]{String.valueOf(id)}) == 0)
                throw new IllegalArgumentException("고칠 내역을 찾을 수 없습니다");
        } else {
            String date = v.getAsString("date");
            v.put("time", date.equals(fmt("yyyy-MM-dd", now)) ? fmt("HH:mm", now) : "");
            v.put("who", setting("who", ""));
            v.put("created", now);
            v.put("uid", newUid());
            id = d.insertOrThrow("entries", null, v);
        }
        // 사용처 → 분류를 기억해 다음 자동 기록에 쓴다
        // (아내 국민카드라서 '인터넷 쇼핑'이 된 내역은 그 가게의 분류로 기억하지 않는다 — 남편이 같은 가게에서 쓰면 다른 분류일 수 있다)
        String who = "";
        try (Cursor c = d.rawQuery("SELECT who FROM entries WHERE id=?", new String[]{String.valueOf(id)})) {
            if (c.moveToFirst() && c.getString(0) != null) who = c.getString(0);
        }
        boolean byCard = kind.equals("out") && Parser.isWifeKbCard(who, v.getAsString("method")) && SHOP_KEY.equals(catKey(cat));
        if (kind.equals("out") && !memo.isEmpty() && !cat.isEmpty() && !cat.equals("미분류") && !byCard)
            d.execSQL("INSERT OR REPLACE INTO rules(merchant, category) VALUES (?,?)", new Object[]{memo, cat});
        // v2.5: 자동 기록의 이름을 고쳤으면 다음 같은 결제에도 그 이름·분류로 적는다
        learnAlias(d, "id=?", String.valueOf(id));
        learnMethod(d, "id=?", String.valueOf(id));     // v2.6: 결제수단을 고쳤으면 같은 알림은 다음부터 그 카드로
        return id;
    }

    /** 지운 내역은 표시만 해 두었다가(상대 폰에도 지워지도록) 공유가 끝나면 그대로 숨겨 둔다 */
    public synchronized void remove(long id) {
        ContentValues v = new ContentValues();
        v.put("deleted", 1);
        v.put("dirty", 1);
        v.put("updated", System.currentTimeMillis());
        if (getWritableDatabase().update("entries", v, "id=? AND deleted=0", new String[]{String.valueOf(id)}) == 0)
            throw new IllegalArgumentException("지울 내역을 찾을 수 없습니다");
    }

    public synchronized void category(String kind, String name, String action) {
        kind = normKind(kind);
        name = cut(name, 30);
        if (name.isEmpty()) throw new IllegalArgumentException("분류 이름을 입력해 주세요");
        SQLiteDatabase d = getWritableDatabase();
        if ("add".equals(action)) {
            try (Cursor c = d.rawQuery("SELECT 1 FROM categories WHERE kind=? AND name=?", new String[]{kind, name})) {
                if (c.moveToFirst()) throw new IllegalArgumentException("이미 있는 분류입니다");
            }
            d.execSQL("INSERT INTO categories(kind,name,sort) VALUES (?,?,(SELECT COALESCE(MAX(sort),0)+1 FROM categories WHERE kind=?))",
                    new Object[]{kind, name, kind});
        } else if ("delete".equals(action)) {
            // 목록에서만 뺀다. 이미 적은 내역의 분류 이름은 그대로 둔다
            d.delete("categories", "kind=? AND name=?", new String[]{kind, name});
        } else {
            throw new IllegalArgumentException("알 수 없는 요청");
        }
        // v2.1: 분류 목록도 시트로 공유한다 — 바꾼 쪽 목록 전체가 상대 폰에 그대로 적용된다
        put("cat_updated", String.valueOf(System.currentTimeMillis()));
        put("cat_dirty", "1");
    }

    /** 받은 알림 원본 공유용 줄의 고유번호 머리 (v2.5): 'raw-' + 내역의 고유번호. 분류 목록 줄과 같은 방식 */
    static final String RAW_UID = "raw-";

    /** 분류 목록 공유용 줄의 고유번호. 시트에는 '삭제' 표시가 된 한 줄로 올라가 옛 버전 앱·내역 목록에는 보이지 않는다 */
    static final String CAT_UID = "cfg-categories";

    private JSONObject categoryRow() throws JSONException {
        JSONObject cats = new JSONObject();
        cats.put("out", new JSONArray());
        cats.put("in", new JSONArray());
        try (Cursor c = getReadableDatabase().rawQuery("SELECT kind, name FROM categories ORDER BY sort, id", null)) {
            while (c.moveToNext()) cats.getJSONArray(c.getString(0)).put(c.getString(1));
        }
        JSONObject o = new JSONObject();
        o.put("uid", CAT_UID);
        o.put("date", "2000-01-01");
        o.put("time", "");
        o.put("kind", "out");
        o.put("category", "(분류 목록)");
        o.put("method", "");
        o.put("memo", cats.toString());
        o.put("who", setting("who", ""));
        o.put("amount", 0);
        o.put("updated", Long.parseLong(setting("cat_updated", "0")));
        o.put("deleted", 1);
        return o;
    }

    /** 시트에서 받은 분류 목록으로 내 목록을 통째로 바꾼다 (더 나중에 바꾼 쪽이 남는다). 바뀌었으면 true */
    private boolean applyCategories(SQLiteDatabase d, JSONObject r) {
        long updated = r.optLong("updated", 0);
        if (updated <= Long.parseLong(setting("cat_updated", "0"))) return false;
        try {
            JSONObject cats = new JSONObject(r.optString("memo"));
            JSONArray out = cats.getJSONArray("out"), in = cats.getJSONArray("in");
            if (out.length() == 0 && in.length() == 0) return false;
            d.delete("categories", null, null);
            for (int i = 0; i < out.length(); i++)
                d.execSQL("INSERT OR IGNORE INTO categories(kind,name,sort) VALUES ('out',?,?)", new Object[]{cut(out.getString(i), 30), i});
            for (int i = 0; i < in.length(); i++)
                d.execSQL("INSERT OR IGNORE INTO categories(kind,name,sort) VALUES ('in',?,?)", new Object[]{cut(in.getString(i), 30), i});
        } catch (JSONException e) {
            return false;       // 시트에서 손으로 망가뜨린 줄
        }
        d.execSQL("INSERT OR REPLACE INTO settings(key,value) VALUES ('cat_updated',?)", new Object[]{String.valueOf(updated)});
        d.execSQL("INSERT OR REPLACE INTO settings(key,value) VALUES ('cat_dirty','0')");
        return true;
    }

    private void ensureCategory(SQLiteDatabase d, String kind, String name) {
        if (name == null || name.isEmpty()) return;
        d.execSQL("INSERT OR IGNORE INTO categories(kind,name,sort) VALUES (?,?,(SELECT COALESCE(MAX(sort),0)+1 FROM categories WHERE kind=?))",
                new Object[]{kind, name, kind});
    }

    /**
     * 사용자가 내역에서 정해 둔 분류 찾기: 같은 사용처가 있으면 그 분류, 없으면 가장 비슷한 사용처의 분류 (v1.6).
     * 정해 둔 것이 없으면 빈 문자열.
     */
    public String learnedCategory(String merchant) {
        merchant = merchant == null ? "" : merchant.trim();
        if (merchant.isEmpty()) return "";
        if (Parser.isNaverShopping(merchant)) return shopCategory(getWritableDatabase());      // v2.5
        String best = "";
        int bestScore = 0, bestLen = 0;
        try (Cursor c = getReadableDatabase().rawQuery("SELECT merchant, category FROM rules", null)) {
            while (c.moveToNext()) {
                String m = c.getString(0);
                if (m.equals(merchant)) return c.getString(1);
                int s = Parser.similarity(m, merchant);
                if (s > bestScore || (s == bestScore && s > 0 && m.length() > bestLen)) {
                    bestScore = s;
                    bestLen = m.length();
                    best = c.getString(1);
                }
            }
        }
        return best;
    }

    String categoryFor(String merchant) {
        String learned = learnedCategory(merchant);
        return learned.isEmpty() ? Parser.guessCategory(merchant) : learned;
    }

    // ───────────── 알림 자동 기록 ─────────────
    /** 알림 하나를 받아 결제면 가계부에 적는다. 돌려주는 값은 처리 결과(기록·중복·건너뜀 까닭). */
    public synchronized String capture(String pkg, String label, String title, String text, long ts) {
        // v1.7: 앱을 가리지 않고 모든 알림을 본다. 금액·거래 문구가 없는 알림(대화·뉴스 등)은 기록에도 남기지 않는다
        if (!Parser.acceptSource(label, title, text)) {
            // v2.3: 금액은 없지만 품목을 알려 주는 구매 알림(네이버 '○○ 외 상품이 결제되었습니다')은 가까운 카드·은행 내역에 품목으로 붙인다
            String item = Parser.itemOnly(label, title, text);
            return item.isEmpty() ? "거래 알림 아님" : attachItem(pkg, label, title, text, item, ts);
        }
        String hash = Integer.toHexString((pkg + "|" + title + "|" + text).hashCode());
        SQLiteDatabase d = getWritableDatabase();
        try (Cursor c = d.rawQuery("SELECT 1 FROM notilog WHERE hash=?", new String[]{hash})) {
            if (c.moveToFirst()) return "같은 알림";      // 같은 알림이 다시 올라온 것(갱신)
        }
        Parser.Result r = Parser.parse(label, title, text);
        String result;
        if (!r.ok) {
            result = "건너뜀: " + r.reason;
        } else {
            String raw = "[" + label + "] " + title + "\n" + text;
            // v2.6: 같은 출처의 알림에 사용자가 결제수단(카드)을 정해 두었으면 그것으로 적는다
            String mm = mappedMethod(d, Parser.sourceKey(label, title), r.method);
            if (mm != null) r.method = mm;
            // v2.5: 사용자가 전에 이름을 고쳐 둔 결제(알림의 사용처·금액이 같음)면 그 이름·분류로 적는다
            String[] al = r.kind.equals("out") ? alias(d, r.merchant, r.amount) : null;
            if (al != null) r.merchant = al[0];
            long dupId = 0;
            String dupMemo = "";
            // 같은 결제를 다른 앱이 또 알린 것인지 찾는다: 구분·금액이 같고 앞뒤 1시간 안의 자동 기록 (v1.7, 간격은 v1.8에서 1시간)
            // 단 같은 앱이 이미 알린 내역이면 진짜 두 번 결제한 것으로 보고 따로 적는다(같은 가게에서 같은 금액을 두 번)
            String tag = "[" + label + "] ";
            String dupMethod = "", dupCat = "";
            try (Cursor c = d.rawQuery("SELECT id, memo, raw, method, category FROM entries WHERE deleted=0 AND auto=1 AND kind=? AND amount=?"
                            + " AND created BETWEEN ? AND ? ORDER BY id DESC",
                    new String[]{r.kind, String.valueOf(r.amount), String.valueOf(ts - DUP_WINDOW), String.valueOf(ts + DUP_WINDOW)})) {
                while (c.moveToNext()) {
                    if (c.getString(2).contains(tag)) continue;
                    dupId = c.getLong(0);
                    dupMemo = c.getString(1);
                    dupMethod = c.getString(3) == null ? "" : c.getString(3);
                    dupCat = c.getString(4) == null ? "" : c.getString(4);
                    break;
                }
            }
            if (dupId > 0) {
                // 같은 결제의 두 번째 알림(예: 카드사 문자 + 카드 앱 알림, 네이버 구매 알림 + 카드사 승인 알림).
                // 새로 적지 않고 먼저 적은 한 건에 합친다 (v2.0): 사용처는 가장 자세한 것을 앞에, 나머지는 괄호 안에.
                // 카드 알림이 하나라도 있으면 결제수단은 카드. 분류는 합친 사용처로 다시 정하되 모르면 먼저 것을 둔다
                String merged = Parser.mergeMerchant(dupMemo, r.merchant);
                String method = Parser.mergeMethod(dupMethod, r.method);
                if (!merged.equals(dupMemo) || !method.equals(dupMethod)) {
                    String cat = dupCat;
                    if (r.kind.equals("out") && !merged.equals(dupMemo)) {
                        String c2 = categoryFor(Parser.mainMerchant(merged));
                        if ("미분류".equals(c2)) c2 = categoryFor(merged);
                        if (!"미분류".equals(c2) || cat.isEmpty()) cat = c2;
                    }
                    if (r.kind.equals("out") && al == null && forced(setting("who", ""), method, merged)) cat = shopCategory(d);     // v2.5
                    d.execSQL("UPDATE entries SET memo=?, category=?, method=?, raw=raw||?, updated=?, dirty=1, rawdirty=1 WHERE id=?",
                            new Object[]{merged, cat, method, "\n\n" + raw, ts, dupId});
                } else {
                    d.execSQL("UPDATE entries SET raw=raw||?, rawdirty=1 WHERE id=?", new Object[]{"\n\n" + raw, dupId});
                }
                result = "중복(적지 않음, 먼저 적은 건에 합침): " + merged + " " + r.amount + "원";
            } else {
                // v2.3: 조금 전에 온 품목 알림(금액 없음)이 기다리고 있으면 이 내역에 품목으로 붙인다
                if (r.kind.equals("out") && al == null) {
                    try {
                        String ps = setting("pending_item", "");
                        if (!ps.isEmpty()) {
                            JSONObject p = new JSONObject(ps);
                            long gap = Math.abs(ts - p.getLong("ts"));
                            if (gap > ITEM_WINDOW) {
                                put("pending_item", "");
                            } else if (!raw.contains("[" + p.getString("label") + "] ")
                                    && (gap <= ITEM_NEAR || Parser.relatedShop(r.merchant, p.getString("title")))) {
                                r.merchant = Parser.mergeMerchant(r.merchant, p.getString("item"));
                                raw = raw + "\n\n" + p.getString("raw");
                                put("pending_item", "");
                            }
                        }
                    } catch (JSONException ignored) {
                    }
                }
                ContentValues v = new ContentValues();
                v.put("date", fmt("yyyy-MM-dd", ts));
                v.put("time", fmt("HH:mm", ts));
                v.put("kind", r.kind);
                String cat0 = "기타수입";
                if (r.kind.equals("out")) {
                    if (al != null && !al[1].isEmpty()) {
                        cat0 = al[1];                                   // 사용자가 고쳐 둔 분류
                    } else if (forced(setting("who", ""), r.method, r.merchant)) {
                        cat0 = shopCategory(d);                         // 아내 국민카드 · 네이버쇼핑 → 인터넷 쇼핑
                    } else {
                        cat0 = categoryFor(Parser.mainMerchant(r.merchant));
                        if ("미분류".equals(cat0)) cat0 = categoryFor(r.merchant);
                    }
                } else if (r.merchant.contains("취소")) {
                    cat0 = "결제취소";
                }
                v.put("category", cat0);
                v.put("amount", r.amount);
                v.put("method", r.method);
                v.put("memo", r.merchant);
                v.put("who", setting("who", ""));
                v.put("source", label);
                v.put("raw", raw);
                v.put("auto", 1);
                v.put("rawdirty", 1);
                v.put("created", ts);
                v.put("updated", ts);
                v.put("uid", newUid());
                v.put("dirty", 1);
                d.insert("entries", null, v);
                result = "기록: " + r.merchant + " " + r.amount + "원";
            }
        }
        ContentValues lv = new ContentValues();
        lv.put("ts", ts);
        lv.put("label", label);
        lv.put("title", title);
        lv.put("text", text);
        lv.put("result", result);
        lv.put("hash", hash);
        d.insert("notilog", null, lv);
        d.execSQL("DELETE FROM notilog WHERE id <= (SELECT MAX(id) FROM notilog) - " + LOG_KEEP);
        return result;
    }

    /**
     * 금액 없는 품목 알림(v2.3)을 가까운 시각의 지출 내역에 붙인다. 금액은 카드·은행 알림 것을 그대로 두고 사용처만 합친다.
     * 앞뒤 10분 안의 자동 기록 중 같은 결제로 보이는 것(사용처가 대행사 이름이거나 알림 제목과 비슷) 또는 3분 안의 것, 그중 가장 가까운 것.
     * 아직 카드 알림이 안 왔으면 품목을 잠시 기억해 두었다가(pending_item) 다음 지출 내역이 적힐 때 붙인다.
     */
    private String attachItem(String pkg, String label, String title, String text, String item, long ts) {
        String hash = Integer.toHexString((pkg + "|" + title + "|" + text).hashCode());
        SQLiteDatabase d = getWritableDatabase();
        try (Cursor c = d.rawQuery("SELECT 1 FROM notilog WHERE hash=?", new String[]{hash})) {
            if (c.moveToFirst()) return "같은 알림";
        }
        String raw = "[" + label + "] " + title + "\n" + text;
        String tag = "[" + label + "] ";
        long id = 0;
        String memo = "", cat = "", method = "";
        try (Cursor c = d.rawQuery("SELECT id, memo, raw, category, created, method FROM entries WHERE deleted=0 AND auto=1 AND kind='out'"
                        + " AND created BETWEEN ? AND ? ORDER BY ABS(created - ?)",
                new String[]{String.valueOf(ts - ITEM_WINDOW), String.valueOf(ts + ITEM_WINDOW), String.valueOf(ts)})) {
            while (c.moveToNext()) {
                if (c.getString(2).contains(tag)) continue;     // 이미 이 앱의 알림이 붙은 내역(다른 주문)
                if (Math.abs(c.getLong(4) - ts) > ITEM_NEAR && !Parser.relatedShop(c.getString(1), title)) continue;
                id = c.getLong(0);
                memo = c.getString(1);
                cat = c.getString(3) == null ? "" : c.getString(3);
                method = c.getString(5) == null ? "" : c.getString(5);
                break;
            }
        }
        String result;
        if (id > 0) {
            String merged = Parser.mergeMerchant(memo, item);
            String c2 = categoryFor(Parser.mainMerchant(merged));
            if ("미분류".equals(c2)) c2 = categoryFor(merged);
            if (!"미분류".equals(c2) || cat.isEmpty()) cat = c2;
            if (forced(setting("who", ""), method, merged)) cat = shopCategory(d);      // v2.5
            d.execSQL("UPDATE entries SET memo=?, category=?, raw=raw||?, updated=?, dirty=1, rawdirty=1 WHERE id=?",
                    new Object[]{merged, cat, "\n\n" + raw, ts, id});
            result = "중복(품목 합침): " + merged;
        } else {
            try {
                JSONObject p = new JSONObject();
                p.put("label", label).put("title", title).put("item", item).put("raw", raw).put("ts", ts);
                put("pending_item", p.toString());
            } catch (JSONException ignored) {
            }
            result = "품목 대기: " + item;
        }
        ContentValues lv = new ContentValues();
        lv.put("ts", ts);
        lv.put("label", label);
        lv.put("title", title);
        lv.put("text", text);
        lv.put("result", result);
        lv.put("hash", hash);
        d.insert("notilog", null, lv);
        d.execSQL("DELETE FROM notilog WHERE id <= (SELECT MAX(id) FROM notilog) - " + LOG_KEEP);
        return result;
    }

    // ───────────── 구글 시트 공유 (Sync가 부른다) ─────────────
    /** 아직 시트에 올리지 않은 내역 (지운 것 포함). 한 번에 300건까지 */
    public synchronized JSONArray dirtyRows() throws JSONException {
        JSONArray out = new JSONArray();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT uid, date, time, kind, category, method, memo, who, amount, updated, deleted FROM entries WHERE dirty=1 ORDER BY id LIMIT 300", null)) {
            while (c.moveToNext()) {
                JSONObject o = new JSONObject();
                for (int i = 0; i < SYNC_FIELDS.length; i++) o.put(SYNC_FIELDS[i], c.getString(i));
                o.put("amount", c.getLong(8));
                o.put("updated", c.getLong(9));
                o.put("deleted", c.getInt(10));
                out.put(o);
            }
        }
        if ("1".equals(setting("cat_dirty", "0"))) out.put(categoryRow());
        // v2.5: 받은 알림 원본도 올린다 (상대 폰에서도 내역을 누르면 보이도록). 분류 목록 줄처럼 '삭제' 표시가 된 줄이라
        // 시트 스크립트는 그대로 쓰고, 옛 버전 앱은 건너뛴다. 한 번에 올리는 줄은 모두 합쳐 300줄까지
        int room = 300 - out.length();
        if (room > 0) {
            long now = System.currentTimeMillis();
            try (Cursor c = getReadableDatabase().rawQuery(
                    "SELECT uid, raw FROM entries WHERE rawdirty=1 AND raw<>'' AND uid<>'' ORDER BY id LIMIT " + room, null)) {
                while (c.moveToNext()) {
                    JSONObject o = new JSONObject();
                    o.put("uid", RAW_UID + c.getString(0));
                    o.put("date", "2000-01-01");
                    o.put("time", "");
                    o.put("kind", "out");
                    o.put("category", "(받은 알림)");
                    o.put("method", "");
                    o.put("memo", c.getString(1));
                    o.put("who", setting("who", ""));
                    o.put("amount", 0);
                    o.put("updated", now);
                    o.put("deleted", 1);
                    o.put("rawlen", c.getString(1).length());
                    out.put(o);
                }
            }
        }
        return out;
    }

    /** 올리는 데 성공한 내역의 표시를 지운다. 올리는 사이에 또 고친 내역(updated가 달라짐)은 남겨 둔다 */
    public synchronized void markClean(JSONArray rows) throws JSONException {
        SQLiteDatabase d = getWritableDatabase();
        d.beginTransaction();
        try {
            for (int i = 0; i < rows.length(); i++) {
                JSONObject r = rows.getJSONObject(i);
                if (CAT_UID.equals(r.getString("uid"))) {
                    if (String.valueOf(r.getLong("updated")).equals(setting("cat_updated", "0")))
                        d.execSQL("INSERT OR REPLACE INTO settings(key,value) VALUES ('cat_dirty','0')");
                    continue;
                }
                if (r.getString("uid").startsWith(RAW_UID)) {      // 올리는 사이에 알림이 더 붙은 내역은 남겨 둔다
                    d.execSQL("UPDATE entries SET rawdirty=0 WHERE uid=? AND length(raw)=?",
                            new Object[]{r.getString("uid").substring(RAW_UID.length()), r.optInt("rawlen", -1)});
                    continue;
                }
                d.execSQL("UPDATE entries SET dirty=0 WHERE uid=? AND updated=?", new Object[]{r.getString("uid"), r.getLong("updated")});
            }
            d.setTransactionSuccessful();
        } finally {
            d.endTransaction();
        }
    }

    /** 시트에서 받은 내역을 반영한다. 내 폰에서 더 나중에 고친 내역은 건드리지 않는다. 돌려주는 값 = 바뀐 건수 */
    public synchronized int applyRemote(JSONArray rows) throws JSONException {
        SQLiteDatabase d = getWritableDatabase();
        int changed = 0;
        long now = System.currentTimeMillis();
        List<JSONObject> raws = new ArrayList<>();
        d.beginTransaction();
        try {
            for (int i = 0; i < rows.length(); i++) {
                JSONObject r = rows.getJSONObject(i);
                String uid = r.optString("uid");
                if (uid.isEmpty()) continue;
                if (uid.startsWith(RAW_UID)) {      // 받은 알림 원본은 내역을 다 반영한 뒤에 붙인다
                    raws.add(r);
                    continue;
                }
                if (uid.equals(CAT_UID)) {
                    if (applyCategories(d, r)) changed++;
                    continue;
                }
                String kind;
                long amount;
                String date;
                try {
                    kind = normKind(r.optString("kind"));
                    amount = normAmount(r.optString("amount"));
                    date = normDate(r.optString("date"));
                } catch (IllegalArgumentException e) {
                    continue;       // 시트에서 손으로 망가뜨린 줄은 건너뛴다
                }
                long updated = r.optLong("updated", 0);
                int deleted = r.optInt("deleted", 0) != 0 ? 1 : 0;
                long localUpdated = -1;
                int localDirty = 0;
                try (Cursor c = d.rawQuery("SELECT updated, dirty FROM entries WHERE uid=?", new String[]{uid})) {
                    if (c.moveToFirst()) {
                        localUpdated = c.getLong(0);
                        localDirty = c.getInt(1);
                    }
                }
                if (localUpdated >= 0 && (localUpdated > updated || (localDirty == 1 && localUpdated == updated))) continue;
                if (localUpdated == updated && localUpdated >= 0) continue;         // 이미 같은 내용
                if (localUpdated < 0 && deleted == 1) continue;                     // 모르는 내역의 삭제 소식
                ContentValues v = new ContentValues();
                v.put("date", date);
                v.put("time", cut(r.optString("time"), 5));
                v.put("kind", kind);
                v.put("category", cut(r.optString("category"), 30));
                v.put("amount", amount);
                v.put("method", cut(r.optString("method"), 20));
                v.put("memo", cut(r.optString("memo"), 100));
                v.put("who", cut(r.optString("who"), 10));
                v.put("updated", updated);
                v.put("deleted", deleted);
                v.put("dirty", 0);
                if (localUpdated >= 0) {
                    d.update("entries", v, "uid=?", new String[]{uid});
                    learnAlias(d, "uid=?", uid);        // 상대 폰에서 이름을 고친 내 자동 기록도 기억한다 (v2.5)
                    if (deleted == 0) learnMethod(d, "uid=?", uid);
                } else {
                    v.put("uid", uid);
                    v.put("source", "공유");
                    v.put("created", now);
                    d.insert("entries", null, v);
                }
                if (deleted == 0) ensureCategory(d, kind, v.getAsString("category"));
                changed++;
            }
            // 다른 폰이 받은 알림 원본 (이 폰이 직접 받은 알림은 건드리지 않는다)
            for (JSONObject r : raws) {
                String text = r.optString("memo");
                if (text.isEmpty()) continue;
                d.execSQL("UPDATE entries SET raw=? WHERE uid=? AND rawdirty=0 AND (source='공유' OR raw='') AND raw<>?",
                        new Object[]{text, r.optString("uid").substring(RAW_UID.length()), text});
            }
            d.setTransactionSuccessful();
        } finally {
            d.endTransaction();
        }
        return changed;
    }

    // ───────────── CSV 내보내기·가져오기 (보관·엑셀용) ─────────────
    private static String q(String s) {
        s = s == null ? "" : s;
        return s.matches("(?s).*[\",\\n\\r].*") ? "\"" + s.replace("\"", "\"\"") + "\"" : s;
    }

    public String csv(String ym) {
        StringBuilder sb = new StringBuilder("﻿").append(String.join(",", CSV_HEAD)).append("\r\n");
        boolean all = ym == null || ym.isEmpty() || ym.equals("all");
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT date, time, kind, category, amount, method, memo, who FROM entries WHERE deleted=0"
                        + (all ? "" : " AND date LIKE ?") + " ORDER BY date, time, id", all ? null : new String[]{ym + "-%"})) {
            while (c.moveToNext()) {
                sb.append(c.getString(0)).append(',').append(c.getString(1)).append(',')
                        .append(c.getString(2).equals("in") ? "수입" : "지출").append(',').append(q(c.getString(3))).append(',')
                        .append(c.getLong(4)).append(',').append(q(c.getString(5))).append(',')
                        .append(q(c.getString(6))).append(',').append(q(c.getString(7))).append("\r\n");
            }
        }
        return sb.toString();
    }

    static List<List<String>> parseCsv(String text) {
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (quoted) {
                if (ch == '"') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
                        cell.append('"');
                        i++;
                    } else quoted = false;
                } else cell.append(ch);
            } else if (ch == '"') quoted = true;
            else if (ch == ',') {
                row.add(cell.toString());
                cell.setLength(0);
            } else if (ch == '\n' || ch == '\r') {
                if (ch == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') i++;
                row.add(cell.toString());
                cell.setLength(0);
                rows.add(row);
                row = new ArrayList<>();
            } else cell.append(ch);
        }
        if (cell.length() > 0 || !row.isEmpty()) {
            row.add(cell.toString());
            rows.add(row);
        }
        List<List<String>> out = new ArrayList<>();
        for (List<String> r : rows) {
            boolean any = false;
            for (String s : r) if (!s.trim().isEmpty()) any = true;
            if (any) out.add(r);
        }
        return out;
    }

    /** 내보내기와 같은 열의 CSV를 넣는다. 날짜·시간·구분·금액·내용이 같은 내역이 이미 있으면 건너뛴다. */
    public synchronized JSONObject importCsv(String text) throws JSONException {
        if (text.startsWith("﻿")) text = text.substring(1);
        List<List<String>> rows = parseCsv(text);
        if (rows.isEmpty()) throw new IllegalArgumentException("빈 파일입니다");
        List<String> head = new ArrayList<>();
        for (String h : rows.get(0)) head.add(h.trim());
        for (String need : new String[]{"날짜", "구분", "금액"})
            if (!head.contains(need)) throw new IllegalArgumentException("첫 줄에 '" + need + "' 열이 필요합니다");
        int added = 0, dup = 0;
        JSONArray errors = new JSONArray();
        SQLiteDatabase d = getWritableDatabase();
        long now = System.currentTimeMillis();
        d.beginTransaction();
        try {
            for (int n = 1; n < rows.size(); n++) {
                List<String> r = rows.get(n);
                String[] f = new String[CSV_HEAD.length];
                for (int i = 0; i < CSV_HEAD.length; i++) {
                    int idx = head.indexOf(CSV_HEAD[i]);
                    f[i] = idx >= 0 && idx < r.size() ? r.get(idx).trim() : "";
                }
                String date, kind;
                long amount;
                try {
                    date = normDate(f[0]);
                    kind = normKind(f[2]);
                    amount = normAmount(f[4]);
                } catch (IllegalArgumentException ex) {
                    if (errors.length() < 20) errors.put((n + 1) + "번째 줄: " + ex.getMessage());
                    continue;
                }
                String time = f[1].matches("\\d{1,2}:\\d{2}.*") ? f[1].substring(0, f[1].indexOf(':') + 3) : "";
                if (time.length() == 4) time = "0" + time;
                String memo = cut(f[6], 100);
                try (Cursor c = d.rawQuery("SELECT 1 FROM entries WHERE deleted=0 AND date=? AND time=? AND kind=? AND amount=? AND memo=?",
                        new String[]{date, time, kind, String.valueOf(amount), memo})) {
                    if (c.moveToFirst()) {
                        dup++;
                        continue;
                    }
                }
                ContentValues v = new ContentValues();
                v.put("date", date);
                v.put("time", time);
                v.put("kind", kind);
                v.put("category", cut(f[3], 30));
                v.put("amount", amount);
                v.put("method", cut(f[5], 20));
                v.put("memo", memo);
                v.put("who", cut(f[7], 10));
                v.put("source", "가져오기");
                v.put("created", now);
                v.put("updated", now);
                v.put("uid", newUid());
                v.put("dirty", 1);
                d.insert("entries", null, v);
                ensureCategory(d, kind, cut(f[3], 30));
                added++;
            }
            d.setTransactionSuccessful();
        } finally {
            d.endTransaction();
        }
        JSONObject o = new JSONObject();
        o.put("added", added);
        o.put("dup", dup);
        o.put("errors", errors);
        return o;
    }
}
