/** Stateless validation shared by the risk worker and deterministic book replay. */
final class Risk {
    static final long MAX_PRICE = 100_000_000L;
    static final long MAX_QTY = 100_000L;

    private Risk() {}

    /** Returns null for a valid command, otherwise a stable rejection reason. */
    static String validate(Command c) {
        if (c == null || !validId(c.id())) return "Invalid command ID";
        if (!validSymbol(c.symbol())) return "Symbol must be 1-16 uppercase letters or digits";
        boolean cancel = "CANCEL".equals(c.action());
        boolean modify = "MODIFY".equals(c.action());
        boolean fresh = "NEW".equals(c.action());
        if (!fresh && !cancel && !modify) return "Unknown action";
        if (fresh && present(c.targetId())) return "NEW has no target";
        if (!fresh && (!validId(c.targetId()) || c.id().equals(c.targetId()))) {
            return "A distinct target order ID is required";
        }
        if ((fresh || present(c.side())) && !"BUY".equals(c.side()) && !"SELL".equals(c.side())) {
            return "Side must be BUY or SELL";
        }
        boolean market = "MARKET".equals(c.type());
        if ((fresh || present(c.type())) && !market && !"LIMIT".equals(c.type())
                && !"IOC".equals(c.type()) && !"FOK".equals(c.type())) {
            return "Unsupported order type";
        }
        if (modify && present(c.type()) && !"LIMIT".equals(c.type())) {
            return "Only resting LIMIT orders may be modified";
        }
        if (c.qty() < (cancel ? 0 : 1) || c.qty() > MAX_QTY) {
            return "Quantity must be 1-100000";
        }
        if (c.price() < (cancel || market ? 0 : 1) || c.price() > MAX_PRICE) {
            return "Price outside permitted tick range";
        }
        return null;
    }

    // ASCII allowlists keep the hot path allocation-free and identifiers unambiguous.
    static boolean validSymbol(String s) {
        if (!present(s) || s.length() > 16) return false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (!(ch >= 'A' && ch <= 'Z' || ch >= '0' && ch <= '9')) return false;
        }
        return true;
    }

    static boolean validId(String s) {
        if (!present(s) || s.length() > 64) return false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (!(ch >= 'A' && ch <= 'Z' || ch >= 'a' && ch <= 'z'
                    || ch >= '0' && ch <= '9' || ch == '-' || ch == '_')) return false;
        }
        return true;
    }

    private static boolean present(String value) {
        return value != null && !value.isEmpty();
    }
}
