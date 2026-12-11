package kr.gagyebu.app;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 결제 알림 문구에서 금액·사용처를 뽑는다. 안드로이드 클래스를 쓰지 않아 PC에서도 그대로 시험할 수 있다.
 * 카드사·은행마다 문구가 달라 규칙은 '느슨하게 뽑고, 틀리면 앱에서 고친다'가 원칙이다.
 */
public final class Parser {
    private Parser() {}

    public static final class Result {
        public boolean ok;
        public String kind = "out";      // out(지출) / in(수입)
        public long amount;
        public String merchant = "";
        public String method = "카드";
        public String reason = "";       // 기록하지 않은 까닭
    }

    private static final Pattern AMT = Pattern.compile("(\\d{1,3}(?:,\\d{3})+|\\d+)\\s*원");
    // 알림을 보낸 앱 이름에 이 말이 있으면 결제 알림 후보로 본다
    private static final Pattern FIN = Pattern.compile(
            "카드|페이|은행|뱅크|금고|증권|네이버|NAVER|쿠팡|토스|월렛|Wallet|Pay|BANK|디지로카|로카|LOCA|우리WON|농협", Pattern.CASE_INSENSITIVE);
    // 문자·메신저 앱은 대화가 섞이므로 더 엄격하게 본다
    private static final Pattern MSG = Pattern.compile("메시지|Messages|문자|카카오톡|KakaoTalk", Pattern.CASE_INSENSITIVE);
    private static final Pattern MSG_WHO = Pattern.compile("카드|페이|은행|뱅크|Web발신|체크|농협|NH|신협|새마을|우체국");
    // 보낸 이를 몰라도 '기계가 보낸 거래 문구'로 볼 만한 모양: 날짜·시각, 가린 이름(홍*동), 잔액·누적·일시불 등 (v1.7)
    private static final Pattern MSG_FORM = Pattern.compile(
            "\\d{1,2}/\\d{1,2}|\\d{1,2}:\\d{2}|[가-힣]\\*[가-힣]|\\d\\*{2,}|\\*{2,}\\d|잔액|누적|일시불|할부|\\[[^\\]]{2,12}\\]");
    // 돈이 나가거나 들어온 것이 분명한 말 (v1.7: 모든 앱의 알림을 받으므로, 모르는 앱은 이 말이 있어야 적는다)
    private static final Pattern STRONG = Pattern.compile("승인|결제|출금|입금|이체|송금|납부|인출|충전|환불|보냈|받았");
    private static final Pattern PAY = Pattern.compile("승인|결제|출금|사용|이용|구매|주문|체크|이체|송금|납부|인출|충전|환불|보냈");
    private static final Pattern INCOME = Pattern.compile("입금|환불|받았|님이[^\\n]{0,30}보냈");
    // 모르는 앱(쇼핑·뉴스 등)의 가격·홍보 알림을 걸러 내는 말
    private static final Pattern NEG_AD = Pattern.compile("할인|특가|세일|무료|%|장바구니|시세|주가|리뷰|후기|찜|추천|최저가|타임딜|핫딜");
    private static final Pattern NEG = Pattern.compile(
            "\\(광고\\)|\\[광고\\]|거절|실패|예정|명세서|인증번호|본인확인|청구|결제일|한도초과|이벤트|혜택|쿠폰|응모|당첨");
    private static final Pattern SKIP_BEFORE = Pattern.compile("누적|잔액|잔여|한도|포인트|적립|할인|쿠폰");
    // 사용처를 고를 때 지워 낼 말들
    private static final String[] STRIP = {
            "\\[[^\\]]*\\]", "\\([^)]*\\)",
            "(?:누적|잔액|잔여|한도)[^\\n]*",
            "-?(?:\\d{1,3}(?:,\\d{3})+|\\d+)\\s*원",
            "\\d{4}[-./]\\d{1,2}[-./]\\d{1,2}", "\\d{1,2}/\\d{1,2}", "\\d{1,2}월\\s*\\d{1,2}일",
            "\\d{1,2}:\\d{2}(?::\\d{2})?",
            "\\d+개월", "일시불", "할부", "해외승인", "승인취소", "승인", "취소",
            // 문장형 알림(네이버·쿠팡 등)의 꾸밈말
            "주문하신|구매하신|결제하신|구매확정|주문완료|결제금액|결제완료|총\\s*금액|스마트스토어|상품[의이을]?(?=\\s|$)",
            "결제[가를]?", "완료", "출금", "입금", "사용", "이용", "체크", "구매", "주문",
            "자동이체", "이체", "송금", "납부", "인출", "충전", "환불",
            "보냈습니다|보냈어요|받았습니다|받았어요",
            "되었습니다|됐습니다|하였습니다|했습니다|입니다|습니다|되었어요|됐어요|했어요",
            "\\S*\\*\\S*", "\\S+님",
            "\\S*카드\\S*", "[가-힣A-Za-z]{2,6}\\d{4}",
            "[\\d*]{4,}",
    };
    private static final Pattern PG = Pattern.compile("네이버페이|NAVER|네이버|쿠팡|카카오페이|토스|페이코|PAYCO|KG이니시스|이니시스|나이스|NICE|다날",
            Pattern.CASE_INSENSITIVE);

    /** 금융 앱(카드·은행·페이 등)으로 보이는 이름인지 — 이런 앱은 문구를 느슨하게, 모르는 앱은 엄격하게 읽는다 */
    static boolean isFinApp(String label) {
        return FIN.matcher(nz(label)).find();
    }

    static boolean isMessenger(String label) {
        return MSG.matcher(nz(label)).find();
    }

    /**
     * 이 알림을 거래 알림 후보로 볼지. v1.7부터 앱 이름 목록으로 거르지 않고 **모든 앱**의 알림을 받는다.
     * 금액(○○원)이 없으면 버리고, 금융 앱이 아니면 돈이 오간 말(승인·결제·입금·출금·이체 등)이 있어야 한다.
     * 문자·카카오톡은 가족·지인 대화("3만원 결제했어")가 적히지 않게, 웹 발신이거나 보낸 이가 전화번호·금융사 이름이거나
     * 문구가 기계가 보낸 모양(날짜·시각·가린 이름·잔액 등)일 때만 받는다.
     */
    public static boolean acceptSource(String label, String title, String text) {
        String ti = nz(title), tx = nz(text), all = ti + "\n" + tx;
        if (!AMT.matcher(all).find()) return false;
        if (isMessenger(label)) {
            boolean official = tx.contains("Web발신") || ti.matches("[\\d\\-+ ()]{4,}") || MSG_WHO.matcher(ti).find()
                    || MSG_FORM.matcher(tx).find();
            return official && STRONG.matcher(all).find();
        }
        return isFinApp(label) || STRONG.matcher(all).find();
    }

    // ───────────── 금액 없는 구매 알림 = 품목 (v2.3) ─────────────
    private static final Pattern ITEM_DONE = Pattern.compile("결제\\s*가?\\s*(?:되었|됐|완료)|주문\\s*이?\\s*(?:되었|됐|완료)");
    private static final Pattern ITEM_NEG = Pattern.compile("취소|확정|배송|발송|도착|리뷰|후기|문의|반품|교환");

    /**
     * 금액이 없는 구매 알림(네이버 '○○ 외 상품이 결제되었습니다' 등)에서 품목 이름만 뽑는다. 아니면 "".
     * 금액은 카드·은행 알림이 따로 알려 주므로, 이 품목은 가까운 시각의 그 내역에 붙여 쓴다(Db.capture).
     * 쇼핑·간편결제 앱(네이버·쿠팡 등)의 알림이고 '결제되었습니다·주문 완료' 꼴일 때만 본다.
     */
    public static String itemOnly(String label, String title, String text) {
        String ti = nz(title), tx = nz(text), all = ti + "\n" + tx;
        if (AMT.matcher(all).find()) return "";
        if (!PG.matcher(nz(label)).find()) return "";
        if (!ITEM_DONE.matcher(all).find()) return "";
        if (NEG.matcher(all).find() || ITEM_NEG.matcher(all).find()) return "";
        String item = merchant(tx);
        return isGateway(item) ? "" : item;
    }

    /** 품목 알림(제목 = 가게 이름일 때가 많다)이 이 내역과 같은 결제로 보이는지: 내역 사용처가 결제 대행사 이름이거나 알림 제목과 비슷할 때 */
    public static boolean relatedShop(String memo, String title) {
        return PG.matcher(nz(memo)).find() || similarity(memo, title) > 0;
    }

    public static Result parse(String label, String title, String text) {
        Result r = new Result();
        label = nz(label);
        title = nz(title);
        text = nz(text);
        String all = title + "\n" + text;

        if (NEG.matcher(all).find()) { r.reason = "광고·안내 문구"; return r; }
        // 금융 앱·문자·카카오톡이 아닌 모르는 앱(쇼핑·배달·뉴스 등)은 가격·홍보 알림이 많아 더 엄격하게 본다.
        // 앱 이름이 없으면(PC 시험 등) 예전처럼 느슨하게 읽는다
        boolean strict = !label.isEmpty() && !isFinApp(label) && !isMessenger(label);
        if (strict && NEG_AD.matcher(all).find()) { r.reason = "광고·안내 문구"; return r; }
        boolean income = INCOME.matcher(all).find() && !all.contains("승인");
        boolean cancel = all.contains("취소");
        if (!income && !(strict ? STRONG : PAY).matcher(all).find()) { r.reason = "결제 문구 아님"; return r; }

        // 금액: 누적·잔액 등 뒤에 붙은 금액은 건너뛰고 처음 나오는 금액
        Matcher m = AMT.matcher(all);
        long amount = 0;
        while (m.find()) {
            String before = all.substring(Math.max(0, m.start() - 8), m.start());
            int nl = before.lastIndexOf('\n');
            if (nl >= 0) before = before.substring(nl + 1);
            if (SKIP_BEFORE.matcher(before).find()) continue;
            try {
                amount = Long.parseLong(m.group(1).replace(",", ""));
            } catch (NumberFormatException e) {
                amount = 0;
            }
            if (amount > 0) break;
        }
        if (amount <= 0) { r.reason = "금액 없음"; return r; }

        r.ok = true;
        r.amount = amount;
        r.kind = (income || cancel) ? "in" : "out";
        r.merchant = merchant(text);
        if (r.merchant.isEmpty()) r.merchant = merchant(title);
        if (r.merchant.isEmpty()) r.merchant = label;
        if (cancel) r.merchant = (r.merchant + " (결제 취소)").trim();

        String src = label + " " + title;
        if (all.contains("승인") || all.contains("체크카드")) r.method = "카드";
        else if (src.contains("은행") || src.contains("뱅크") || all.contains("출금") || all.contains("이체") || all.contains("송금") || income) r.method = "계좌이체";
        else if (src.contains("카드")) r.method = "카드";
        else if (src.contains("페이") || src.toLowerCase().contains("pay")) r.method = "간편결제";
        // v2.1: 카드·계좌이체는 뭉쳐 두지 않고 카드사·은행 이름으로 적는다 (모르면 '카드'·'계좌이체' 그대로)
        if (r.method.equals("카드") || r.method.equals("계좌이체")) {
            String who = issuer(label, title, text, r.method.equals("카드"));
            if (!who.isEmpty()) r.method = who;
        }
        return r;
    }

    // ───────────── 카드사·은행 이름 (v2.1) ─────────────
    // {카드 이름, 은행 이름(없으면 ""), 문구에서 찾는 이름, 앱 이름에서만 찾는 말(없으면 "")}
    private static final String[][] ISSUERS = {
            {"현대카드", "", "현대", ""},
            {"우리카드", "우리은행", "우리", ""},
            {"롯데카드", "", "롯데", "디지로카|로카|LOCA"},
            {"삼성카드", "", "삼성", "monimo|모니모"},
            {"신한카드", "신한은행", "신한", ""},
            {"국민카드", "국민은행", "KB국민|국민|KB|케이비", "스타뱅킹|리브"},
            {"하나카드", "하나은행", "하나", "원큐"},
            {"농협카드", "농협은행", "NH농협|농협|NH", "올원|콕뱅크"},
            {"BC카드", "", "BC|비씨", "페이북|paybooc"},
            {"씨티카드", "씨티은행", "씨티|citi", ""},
            {"기업카드", "기업은행", "IBK기업|IBK|기업", "i-ONE|아이원"},
            {"카카오뱅크카드", "카카오뱅크", "카카오뱅크|kakaobank", ""},
            {"토스뱅크카드", "토스뱅크", "토스뱅크", "^토스$"},
            {"케이뱅크카드", "케이뱅크", "케이뱅크|K뱅크|Kbank", ""},
            {"SC제일카드", "SC제일은행", "SC제일|제일", ""},
            {"새마을금고카드", "새마을금고", "새마을금고|새마을|MG", ""},
            {"신협카드", "신협", "신협", ""},
            {"우체국카드", "우체국", "우체국", ""},
            {"수협카드", "수협은행", "수협", ""},
            {"부산카드", "부산은행", "부산", ""},
            {"경남카드", "경남은행", "경남", ""},
            {"광주카드", "광주은행", "광주", ""},
            {"전북카드", "전북은행", "전북", ""},
            {"제주카드", "제주은행", "제주", ""},
            {"iM뱅크카드", "iM뱅크", "iM뱅크|아이엠뱅크|대구", ""},
            {"산업카드", "산업은행", "KDB산업|산업|KDB", ""},
    };
    private static final Pattern PAY_APP = Pattern.compile("월렛|Wallet|삼성\\s*페이|Samsung", Pattern.CASE_INSENSITIVE);

    /**
     * 알림에서 카드사(card=true) 또는 은행(card=false) 이름을 찾는다. 못 찾으면 "".
     * 앱 이름을 가장 믿고(문자·카카오톡은 제외), 다음으로 제목, 본문 순으로 본다.
     * '우리'·'하나'처럼 흔한 말은 뒤에 카드·체크·은행이 붙거나 카드번호·[ ]와 함께 있을 때만 인정한다(가게 이름 오인식 방지).
     */
    public static String issuer(String label, String title, String text, boolean card) {
        String lb = isMessenger(label) ? "" : nz(label);
        String sfx = card ? "(?:WON)?\\s*(?:카드|체크)" : "(?:WON)?\\s*(?:은행|뱅크|뱅킹|bank)";
        String hit = issuerIn(lb, sfx, card);
        if (!hit.isEmpty()) return hit;
        if (!lb.isEmpty() && !PAY_APP.matcher(lb).find()) {     // 앱 이름은 이름만 있어도 인정 (예: '우리WON뱅킹'의 체크카드 승인)
            for (String[] b : ISSUERS) {
                String name = card ? b[0] : b[1];
                if (name.isEmpty()) continue;
                if (Pattern.compile(b[3].isEmpty() ? b[2] : b[2] + "|" + b[3], Pattern.CASE_INSENSITIVE).matcher(lb).find()) return name;
            }
        }
        hit = issuerIn(nz(title), sfx, card);
        if (!hit.isEmpty()) return hit;
        hit = issuerIn(nz(text), sfx, card);
        if (!hit.isEmpty()) return hit;
        // 본문 머리: '우리(1234)승인', '신한 1234', '[KB]', (은행) '농협 출금'
        String all = nz(title) + "\n" + nz(text);
        for (String[] b : ISSUERS) {
            String name = card ? b[0] : b[1];
            if (name.isEmpty()) continue;
            String n = "(?:" + b[2] + ")";
            String p = "(?:^|[\\s\\[\\(])" + n + "\\s*[\\(\\[]?[\\d*]{3,}|\\[" + n + "\\]" + (card ? "" : "|(?:^|[\\s\\[\\(])" + n + "\\s*(?:입출금|입금|출금)");
            if (Pattern.compile(p, Pattern.CASE_INSENSITIVE).matcher(all).find()) return name;
        }
        return "";
    }

    private static String issuerIn(String s, String sfx, boolean card) {
        if (s.isEmpty()) return "";
        for (String[] b : ISSUERS) {
            String name = card ? b[0] : b[1];
            if (name.isEmpty()) continue;
            if (s.contains(name) || Pattern.compile("(?:" + b[2] + ")" + sfx, Pattern.CASE_INSENSITIVE).matcher(s).find()) return name;
        }
        return "";
    }

    /** 합쳐진 알림 원본(raw: "[앱 이름] 제목\n본문" 이 "\n\n"으로 이어짐)에서 카드사·은행 이름을 찾는다 — 옛 내역 고치기용 */
    public static String issuerFromRaw(String raw, boolean card) {
        for (String seg : nz(raw).split("\\n\\n(?=\\[)")) {
            Matcher m = Pattern.compile("(?s)^\\[([^\\]]*)\\] ([^\\n]*)\\n?(.*)$").matcher(seg);
            if (!m.matches()) continue;
            String who = issuer(m.group(1), m.group(2), m.group(3), card);
            if (!who.isEmpty()) return who;
        }
        return "";
    }

    // ───────────── 정해 둔 분류 (v2.5) ─────────────
    private static final Pattern NAVER_SHOP = Pattern.compile("(네이버|NAVER)\\s*(쇼핑|SHOPPING)", Pattern.CASE_INSENSITIVE);
    private static final Pattern KB_CARD = Pattern.compile("국민\\s*카드|KB\\s*카드|케이비\\s*카드", Pattern.CASE_INSENSITIVE);

    /** 구매처가 네이버쇼핑인지 (v2.5: 분류는 언제나 '인터넷 쇼핑') */
    public static boolean isNaverShopping(String merchant) {
        return NAVER_SHOP.matcher(nz(merchant)).find();
    }

    /** 아내가 국민카드로 결제한 것인지 (v2.5: 분류는 언제나 '인터넷 쇼핑'). 사용자 이름에 '아내'가 들어 있어야 한다 */
    public static boolean isWifeKbCard(String who, String method) {
        return nz(who).contains("아내") && KB_CARD.matcher(nz(method)).find();
    }

    /** 받은 알림 원본(알림 하나짜리)을 다시 해석한다. 여러 알림이 합쳐졌거나 해석할 수 없으면 null */
    public static Result parseRaw(String raw) {
        String[] segs = nz(raw).split("\\n\\n(?=\\[)");
        if (segs.length != 1) return null;
        Matcher m = Pattern.compile("(?s)^\\[([^\\]]*)\\] ([^\\n]*)\\n?(.*)$").matcher(segs[0]);
        if (!m.matches()) return null;
        Result r = parse(m.group(1), m.group(2), m.group(3));
        return r.ok ? r : null;
    }

    /**
     * 알림의 출처 열쇠 (v2.6): 보낸 앱 이름 + 제목(금액·날짜·시각은 #로). 같은 곳에서 같은 꼴로 오는 알림을 알아보는 데 쓴다.
     * 예) '[카카오톡] NH농협카드' → '카카오톡|NH농협카드'
     */
    public static String sourceKey(String label, String title) {
        String t = nz(title).replaceAll("[\\d,]+\\s*원", "#원").replaceAll("\\d{1,2}[:/.]\\d{1,2}", "#").replaceAll("\\s+", " ").trim();
        return nz(label).trim() + "|" + t;
    }

    /** 받은 알림 원본(알림 하나짜리)의 출처 열쇠. 여러 알림이 합쳐졌으면 null */
    public static String rawKey(String raw) {
        String[] segs = nz(raw).split("\\n\\n(?=\\[)");
        if (segs.length != 1) return null;
        Matcher m = Pattern.compile("(?s)^\\[([^\\]]*)\\] ([^\\n]*)\\n?(.*)$").matcher(segs[0]);
        return m.matches() ? sourceKey(m.group(1), m.group(2)) : null;
    }

    public static boolean isCard(String method) {
        return nz(method).contains("카드");
    }

    /** 같은 결제의 알림을 합칠 때 결제수단: 카드 알림이 있으면 카드(카드사 이름을 아는 쪽), 이체는 은행 이름을 아는 쪽 */
    public static String mergeMethod(String old, String neu) {
        old = nz(old);
        neu = nz(neu);
        if (isCard(neu)) return isCard(old) && !old.equals("카드") ? old : neu;
        if (old.equals("계좌이체") && !neu.isEmpty() && !neu.equals("현금") && !neu.equals("간편결제")) return neu;
        return old;
    }

    /** 문구에서 금액·날짜·카드 이름 등을 지우고 남는 가장 긴 덩어리를 사용처로 본다 */
    static String merchant(String text) {
        String s = nz(text);
        for (String p : STRIP) s = s.replaceAll(p, "\n");
        String best = "";
        for (String part : s.split("[\\n\\r]+|\\s{2,}")) {
            String t = part.replaceAll("^[\\s\\-:·,./|→]+|[\\s\\-:·,./|→]+$", "").replaceAll("(에서|에게|으로)$", "").trim();
            if (t.length() < 2 || !t.matches(".*[가-힣A-Za-z].*")) continue;
            if (t.length() > best.length()) best = t;
        }
        return best.length() > 40 ? best.substring(0, 40) : best;
    }

    /** 사용처가 결제 대행사(네이버페이·쿠팡 등) 이름뿐인지 — 같은 결제의 다른 알림에 진짜 상호가 있으면 그것을 쓴다 */
    public static boolean isGateway(String merchant) {
        String m = nz(merchant);
        return m.isEmpty() || PG.matcher(m).replaceAll("").replaceAll("[\\s()결제취소]", "").isEmpty();
    }

    /** 사용처가 얼마나 자세한지: 대행사 이름뿐 0 < 대행사 이름이 섞인 가게 이름(네이버스토어 등) 1 < 그 밖의 상호·상품 이름 2 */
    private static int detail(String part) {
        return isGateway(part) ? 0 : PG.matcher(part).find() ? 1 : 2;
    }

    /**
     * 같은 결제를 알린 여러 알림의 사용처를 하나로 합친다 (v2.0). 가장 자세한 것을 앞에, 나머지를 괄호 안에 둔다.
     * 예) 카드 알림 '네이버스토어' + 네이버 알림 '동원참치' → '동원참치 (네이버스토어)'. 알림이 셋 이상이어도 차례로 합쳐진다.
     * 같은 말이거나 한쪽이 다른 쪽에 들어 있으면 긴 것 하나만 남긴다.
     */
    public static String mergeMerchant(String a, String b) {
        final String cancelMark = "(결제 취소)";
        boolean cancel = nz(a).contains(cancelMark) || nz(b).contains(cancelMark);
        java.util.List<String> parts = new java.util.ArrayList<>();
        for (String s : new String[]{a, b}) {
            for (String p : nz(s).replace(cancelMark, "").split("[()]|\\s·\\s")) {
                String t = p.trim();
                if (t.isEmpty()) continue;
                String key = mergeKey(t);
                boolean done = false;
                for (int i = 0; i < parts.size() && !done; i++) {
                    String k = mergeKey(parts.get(i));
                    if (k.equals(key)) { if (t.length() > parts.get(i).length()) parts.set(i, t); done = true; }   // 지점 이름만 다른 경우 긴 쪽
                    else if (k.contains(key)) done = true;
                    else if (key.contains(k)) { parts.set(i, t); done = true; }
                }
                if (!done) parts.add(t);
            }
        }
        if (parts.isEmpty()) return cancel ? cancelMark : "";
        int main = 0;
        for (int i = 1; i < parts.size(); i++) {
            int d = detail(parts.get(i)), dm = detail(parts.get(main));
            if (d > dm || (d == dm && parts.get(i).length() > parts.get(main).length())) main = i;
        }
        // 괄호 안에 '네이버스토어'처럼 가게 이름이 있으면 대행사 이름뿐인 것('네이버페이')은 겹치므로 뺀다
        boolean shop = false;
        for (int i = 0; i < parts.size(); i++) if (i != main && detail(parts.get(i)) == 1) shop = true;
        StringBuilder rest = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i == main || (shop && detail(parts.get(i)) == 0)) continue;
            if (rest.length() > 0) rest.append(" · ");
            rest.append(parts.get(i));
        }
        String out = parts.get(main) + (rest.length() > 0 ? " (" + rest + ")" : "");
        if (out.length() > 85) out = out.substring(0, 85);
        return cancel ? out + " " + cancelMark : out;
    }

    private static String mergeKey(String part) {
        String k = normMerchant(part).toLowerCase();
        return k.isEmpty() ? part.toLowerCase() : k;
    }

    /** 합친 사용처에서 괄호 앞의 가장 자세한 이름만 */
    public static String mainMerchant(String merged) {
        String m = nz(merged);
        int i = m.indexOf(" (");
        return i > 0 ? m.substring(0, i) : m;
    }

    private static final String[][] CATS = {
            {"카페·간식", "스타벅스|커피|카페|투썸|이디야|메가엠지씨|메가MGC|컴포즈|빽다방|폴바셋|할리스|베이커리|파리바게|뚜레쥬르|던킨|배스킨"},
            {"식비", "배달의민족|배민|요기요|쿠팡이츠|식당|마트|이마트|홈플러스|롯데마트|코스트코|트레이더스|GS25|CU|씨유|세븐일레븐|이마트24|편의점|반찬|정육|치킨|피자|버거|맥도날드|롯데리아|김밥|국밥|한식|분식|마켓컬리|컬리"},
            {"교통", "주유|칼텍스|SK에너지|S-OIL|에쓰오일|오일뱅크|택시|카카오T|버스|지하철|코레일|SRT|티머니|하이패스|주차|톨게이트|도로공사|충전"},
            {"의료·건강", "약국|병원|의원|치과|한의원|내과|외과|안과|이비인후과|피부과|헬스|필라테스"},
            {"통신", "SKT|SK텔레콤|KT|LG유플러스|LGU|알뜰폰|통신"},
            {"문화·여가", "넷플릭스|NETFLIX|유튜브|YOUTUBE|디즈니|티빙|웨이브|왓챠|CGV|메가박스|롯데시네마|교보문고|예스24|알라딘|멜론|스포티파이|여행|호텔|숙박|야놀자|여기어때|항공"},
            {"교육", "학원|교육|학습|유치원|어린이집|문구"},
            {"보험", "보험|생명|화재|손해"},
            {"주거·관리비", "관리비|도시가스|한국전력|한전|수도|월세|아파트"},
            {"의류·미용", "무신사|지그재그|에이블리|유니클로|자라|ZARA|미용|헤어|네일|올리브영|화장품"},
            {"생활용품", "쿠팡|네이버|NAVER|11번가|G마켓|지마켓|옥션|다이소|이케아|오늘의집|SSG|쓱"},
    };

    /** 사용처 이름으로 분류를 짐작한다. 모르면 "미분류" */
    public static String guessCategory(String merchant) {
        String m = nz(merchant);
        for (String[] c : CATS) {
            if (Pattern.compile(c[1], Pattern.CASE_INSENSITIVE).matcher(m).find()) return c[0];
        }
        return "미분류";
    }

    // ───────────── 비슷한 사용처 (v1.6) ─────────────
    private static final Pattern BRANCH = Pattern.compile("\\s+\\S{1,8}점$|\\s*(?:본점|직영점|\\d+호점)$");

    /** 사용처 이름을 견주기 좋게 다듬는다: 괄호·(주)·주식회사·띄어 쓴 지점 이름('강남점')·공백·기호를 빼고 소문자로 */
    public static String normMerchant(String merchant) {
        String s = nz(merchant).replaceAll("\\([^)]*\\)|\\[[^\\]]*\\]", " ").replaceAll("주식회사|유한회사|㈜", " ").trim();
        String cut = BRANCH.matcher(s).replaceAll("");
        if (cut.replaceAll("[^가-힣A-Za-z0-9]", "").length() >= 2) s = cut;
        return s.replaceAll("[^가-힣A-Za-z0-9]", "").toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * 사용자가 분류를 정해 둔 사용처(known)와 새 사용처(merchant)가 얼마나 비슷한지. 0 = 다른 곳, 클수록 비슷하다.
     * 100 같은 곳(지점·띄어쓰기만 다름) / 80~ 한쪽이 다른 쪽으로 시작('스타벅스' ↔ '스타벅스강남점')
     * / 60~ 한쪽이 다른 쪽에 들어 있음('올리브영' ↔ 'CJ올리브영') / 40~ 앞 네 글자 이상이 같음('스타벅스강남' ↔ '스타벅스역삼').
     * 결제 대행사 이름(네이버페이·쿠팡 등)은 '쿠팡' ↔ '쿠팡이츠'처럼 다른 곳을 묶지 않도록 같은 이름일 때만 인정한다.
     */
    public static int similarity(String known, String merchant) {
        String a = normMerchant(known), b = normMerchant(merchant);
        if (a.isEmpty() || b.isEmpty()) return 0;
        if (a.equals(b)) return 100;
        if (isGateway(known) || isGateway(merchant)) return 0;
        String s = a.length() <= b.length() ? a : b, l = a.length() <= b.length() ? b : a;
        if (s.length() >= 3 && l.startsWith(s)) return 80 + Math.min(s.length(), 19);
        if (s.length() >= 3 && l.contains(s)) return 60 + Math.min(s.length(), 19);
        int p = 0;
        while (p < s.length() && s.charAt(p) == l.charAt(p)) p++;
        if (p >= 4 && p * 2 >= s.length()) return 40 + Math.min(p, 19);
        return 0;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
