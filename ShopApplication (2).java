package com.example.shop;

//JAVA 17
//COMPILE_OPTIONS -encoding UTF-8 --release 17
//DEPS org.springframework.boot:spring-boot-starter-web:3.3.5

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.*;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/*
 * NovaShop: storefront and admin console in one file.
 * Run with:  jbang ShopApplication.java
 * Open:      http://localhost:8080
 *
 * Shopper demo: demo / demo123. The store admin password is generated at startup
 * and printed in the console (or set NOVASHOP_ADMIN_PASSWORD to choose your own).
 */
@SpringBootApplication
public class ShopApplication {

    public static void main(String[] args) {
        SpringApplication.run(ShopApplication.class, args);
    }
}

// ============================================================
// Data types
// ============================================================

record User(String username, String name, String passwordHash, boolean admin) {}

record Session(String username, Instant expires) {}

record Me(String username, String name, boolean admin) {}

record Product(long id, String name, String category, String emoji, String description,
               long priceCents, int stock, double rating, String badge) {}

record CartLine(long productId, String name, String emoji, long unitCents, int qty,
                long lineCents, int stock) {}

record Cart(List<CartLine> items, int count, long subtotalCents, String shipping,
            long shippingCents, long taxCents, long totalCents) {}

record OrderLine(long productId, String name, String emoji, long unitCents, int qty) {}

record StatusEvent(String status, String note, Instant at) {}

record Order(String id, String owner, String customerName, List<OrderLine> items,
             long subtotalCents, long shippingCents, long taxCents, long totalCents,
             String address, String shipping, String status, List<StatusEvent> timeline,
             Instant placedAt) {}

record Stats(long revenueCents, int orderCount, int openOrders, int lowStock) {}

// Request bodies

record LoginInput(String username, String password) {}

record RegisterInput(String name, String username, String password) {}

record QtyInput(Integer qty) {}

record CheckoutInput(String fullName, String address, String city, String postalCode, String shipping) {}

record StatusInput(String status) {}

record ProductInput(String name, String category, String emoji, String description,
                    Long priceCents, Integer stock, String badge) {}

class ShopException extends RuntimeException {
    final HttpStatus status;
    final Map<String, String> fields;

    ShopException(HttpStatus status, String message) {
        this(status, message, Map.of());
    }

    ShopException(HttpStatus status, String message, Map<String, String> fields) {
        super(message);
        this.status = status;
        this.fields = fields;
    }
}

// ============================================================
// Helpers
// ============================================================

final class Money {
    private Money() {}

    static String usd(long cents) {
        return String.format(Locale.US, "$%,.2f", cents / 100.0);
    }
}

final class Passwords {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int ITERATIONS = 120_000;

    private Passwords() {}

    static String create(String password) {
        byte[] salt = new byte[16];
        RANDOM.nextBytes(salt);
        return encode(password, salt);
    }

    static boolean verify(String password, String stored) {
        String[] parts = stored.split(":");
        byte[] salt = Base64.getDecoder().decode(parts[0]);
        byte[] candidate = encode(password, salt).getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(candidate, stored.getBytes(StandardCharsets.UTF_8));
    }

    private static String encode(String password, byte[] salt) {
        try {
            PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, ITERATIONS, 256);
            byte[] hash = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
            return Base64.getEncoder().encodeToString(salt) + ":" + Base64.getEncoder().encodeToString(hash);
        } catch (Exception e) {
            throw new IllegalStateException("Password hashing failed", e);
        }
    }
}

// ============================================================
// Store logic
// ============================================================

@Service
class ShopService {

    static final int MAX_QTY = 20;
    static final long FREE_SHIPPING_CENTS = 5_000L;
    static final long STANDARD_SHIPPING_CENTS = 599L;
    static final long EXPRESS_SHIPPING_CENTS = 1_499L;
    private static final long TAX_BASIS_POINTS = 800L;   // 8.00%
    private static final Duration SESSION_TTL = Duration.ofHours(12);
    private static final SecureRandom RANDOM = new SecureRandom();

    // Allowed status moves. Each status maps to the statuses it can move to.
    private static final Map<String, Set<String>> NEXT = Map.of(
            "PLACED", Set.of("PACKED", "CANCELLED"),
            "PACKED", Set.of("SHIPPED", "CANCELLED"),
            "SHIPPED", Set.of("DELIVERED"),
            "DELIVERED", Set.<String>of(),
            "CANCELLED", Set.<String>of());

    private final Map<String, User> users = new HashMap<>();
    private final Map<String, Session> sessions = new HashMap<>();
    private final Map<Long, Product> products = new LinkedHashMap<>();
    private final Map<String, LinkedHashMap<Long, Integer>> carts = new HashMap<>();
    private final Map<String, Order> orders = new LinkedHashMap<>();
    private final Map<String, String> idempotency = new HashMap<>();
    private long nextProductId = 1;
    private long nextOrderNo = 100_100;

    ShopService() {
        String adminPassword = System.getenv("NOVASHOP_ADMIN_PASSWORD");
        if (adminPassword == null || adminPassword.isBlank()) {
            byte[] bytes = new byte[9];
            RANDOM.nextBytes(bytes);
            adminPassword = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            System.out.println("NovaShop admin username: admin");
            System.out.println("NovaShop admin password: " + adminPassword);
        }
        users.put("admin", new User("admin", "Store Admin", Passwords.create(adminPassword), true));
        users.put("demo", new User("demo", "Demo Shopper", Passwords.create("demo123"), false));

        seed("Wireless Headphones", "Audio", "🎧", "Over-ear design, 30-hour battery and active noise cancelling.", 5999, 24, 4.6, "Bestseller");
        seed("Smart Watch Pro", "Wearables", "⌚", "Heart-rate, sleep and GPS tracking with a seven-day battery.", 17999, 9, 4.4, "Sale");
        seed("Mechanical Keyboard", "Accessories", "⌨", "Hot-swappable switches, aluminum frame and USB-C.", 12900, 14, 4.7, null);
        seed("LED Desk Lamp", "Home", "💡", "Dimmable with five color temperatures and a USB charging port.", 3499, 40, 4.2, null);
        seed("Ceramic Pour-Over Set", "Kitchen", "☕", "Hand-glazed dripper, carafe and two matching cups.", 4200, 15, 4.8, "New");
        seed("Canvas Everyday Backpack", "Fashion", "🎒", "Water-resistant canvas with a padded 16-inch laptop sleeve.", 6499, 12, 4.5, null);
        seed("Running Shoes", "Fashion", "👟", "Lightweight mesh upper with responsive cushioning.", 8900, 18, 4.3, "Sale");
        seed("Clean Code (Paperback)", "Books", "📚", "A handbook of agile software craftsmanship.", 3250, 30, 4.9, "Bestseller");
        seed("Hydrating Face Serum", "Beauty", "🧴", "Hyaluronic acid serum for everyday hydration.", 2400, 50, 4.1, null);
        seed("Succulent Trio Planter", "Home", "🌿", "Three ceramic planters with drainage trays.", 2800, 3, 4.7, null);
        seed("Yoga Mat Pro", "Fitness", "🧘", "Non-slip 6 mm mat with alignment guides.", 4500, 22, 4.6, null);
        seed("Insulated Water Bottle", "Fitness", "🥤", "Keeps drinks cold for 24 hours. 750 ml.", 1999, 60, 4.4, null);
    }

    private void seed(String name, String category, String emoji, String description,
                      long priceCents, int stock, double rating, String badge) {
        long id = nextProductId++;
        products.put(id, new Product(id, name, category, emoji, description, priceCents, stock, rating, badge));
    }

    // ----- Accounts and sessions -----

    synchronized String login(String username, String password) {
        User user = users.get(username);
        if (user == null || !Passwords.verify(password, user.passwordHash())) {
            throw new ShopException(HttpStatus.UNAUTHORIZED, "Incorrect username or password.");
        }
        return issue(username);
    }

    synchronized String register(String name, String username, String password) {
        Map<String, String> errs = new LinkedHashMap<>();
        if (name.length() < 2) {
            errs.put("name", "Enter your full name.");
        } else if (name.length() > 60) {
            errs.put("name", "Keep your name under 60 characters.");
        }
        if (!username.matches("[a-z0-9_]{3,20}")) {
            errs.put("username", "Use 3 to 20 letters, numbers, or underscores.");
        } else if (users.containsKey(username)) {
            errs.put("username", "That username is taken. Try another.");
        }
        if (password.length() < 8) {
            errs.put("password", "Use at least 8 characters.");
        } else if (password.length() > 72) {
            errs.put("password", "Keep passwords under 72 characters.");
        }
        if (!errs.isEmpty()) {
            throw new ShopException(HttpStatus.BAD_REQUEST, "Please fix the highlighted fields.", errs);
        }
        users.put(username, new User(username, name, Passwords.create(password), false));
        return issue(username);
    }

    private String issue(String username) {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        sessions.put(token, new Session(username, Instant.now().plus(SESSION_TTL)));
        return token;
    }

    synchronized User userFor(String token) {
        Session session = token == null ? null : sessions.get(token);
        if (session == null) {
            throw new ShopException(HttpStatus.UNAUTHORIZED, "Please sign in to continue.");
        }
        if (session.expires().isBefore(Instant.now())) {
            sessions.remove(token);
            throw new ShopException(HttpStatus.UNAUTHORIZED, "Your session has expired. Please sign in again.");
        }
        return users.get(session.username());
    }

    synchronized User adminFor(String token) {
        User user = userFor(token);
        if (!user.admin()) {
            throw new ShopException(HttpStatus.FORBIDDEN, "Only store admins can do that.");
        }
        return user;
    }

    synchronized void logout(String token) {
        if (token != null) sessions.remove(token);
    }

    // ----- Catalog -----

    synchronized List<Product> products(String q, String category, String sort) {
        String needle = q == null ? "" : q.strip().toLowerCase(Locale.ROOT);
        String cat = category == null ? "" : category.strip();
        List<Product> out = new ArrayList<>();
        for (Product p : products.values()) {
            if (!cat.isEmpty() && !p.category().equalsIgnoreCase(cat)) continue;
            String haystack = (p.name() + " " + p.category() + " " + p.description()).toLowerCase(Locale.ROOT);
            if (!needle.isEmpty() && !haystack.contains(needle)) continue;
            out.add(p);
        }
        Comparator<Product> order = switch (sort == null ? "" : sort) {
            case "price-asc" -> Comparator.comparingLong(Product::priceCents);
            case "price-desc" -> Comparator.comparingLong(Product::priceCents).reversed();
            case "rating" -> Comparator.comparingDouble(Product::rating).reversed();
            default -> Comparator.comparingLong(Product::id);
        };
        out.sort(order);
        return out;
    }

    synchronized Product product(long id) {
        Product p = products.get(id);
        if (p == null) {
            throw new ShopException(HttpStatus.NOT_FOUND, "That product doesn't exist or was removed.");
        }
        return p;
    }

    synchronized Product createProduct(ProductInput in) {
        validateProduct(in);
        long id = nextProductId++;
        Product p = build(id, in, 0.0);
        products.put(id, p);
        return p;
    }

    synchronized Product updateProduct(long id, ProductInput in) {
        Product existing = product(id);
        validateProduct(in);
        Product p = build(id, in, existing.rating());
        products.put(id, p);
        return p;
    }

    private static void validateProduct(ProductInput in) {
        Map<String, String> errs = new LinkedHashMap<>();
        if (in.name() == null || in.name().isBlank()) errs.put("name", "Enter a product name.");
        if (in.category() == null || in.category().isBlank()) errs.put("category", "Enter a category.");
        if (in.emoji() == null || in.emoji().isBlank()) errs.put("emoji", "Pick an icon.");
        if (in.priceCents() == null || in.priceCents() < 1) errs.put("priceCents", "Enter a price of at least $0.01.");
        if (in.stock() == null || in.stock() < 0) errs.put("stock", "Stock can't be negative.");
        if (!errs.isEmpty()) {
            throw new ShopException(HttpStatus.BAD_REQUEST, "Please fix the highlighted fields.", errs);
        }
    }

    private static Product build(long id, ProductInput in, double rating) {
        String badge = in.badge() == null || in.badge().isBlank() ? null : in.badge().strip();
        String description = in.description() == null ? "" : in.description().strip();
        return new Product(id, in.name().strip(), in.category().strip(), in.emoji().strip(), description,
                in.priceCents(), in.stock(), rating, badge);
    }

    private static Product withStock(Product p, int stock) {
        return new Product(p.id(), p.name(), p.category(), p.emoji(), p.description(),
                p.priceCents(), stock, p.rating(), p.badge());
    }

    // ----- Cart -----

    private LinkedHashMap<Long, Integer> cartOf(String username) {
        return carts.computeIfAbsent(username, k -> new LinkedHashMap<>());
    }

    synchronized Cart cart(User me, String shipping) {
        return buildCart(me, shipping);
    }

    synchronized Cart addToCart(User me, long id, int qty) {
        if (qty < 1 || qty > MAX_QTY) {
            throw new ShopException(HttpStatus.BAD_REQUEST, "Choose a quantity from 1 to " + MAX_QTY + ".");
        }
        Product p = product(id);
        if (p.stock() == 0) {
            throw new ShopException(HttpStatus.CONFLICT, p.name() + " is sold out.");
        }
        LinkedHashMap<Long, Integer> cart = cartOf(me.username());
        int next = Math.min(MAX_QTY, cart.getOrDefault(id, 0) + qty);
        if (next > p.stock()) {
            throw new ShopException(HttpStatus.CONFLICT, "Only " + p.stock() + " of " + p.name() + " left.");
        }
        cart.put(id, next);
        return buildCart(me, "standard");
    }

    synchronized Cart setQty(User me, long id, int qty) {
        if (qty < 0 || qty > MAX_QTY) {
            throw new ShopException(HttpStatus.BAD_REQUEST, "Choose a quantity from 0 to " + MAX_QTY + ".");
        }
        LinkedHashMap<Long, Integer> cart = cartOf(me.username());
        if (qty == 0) {
            cart.remove(id);
        } else {
            Product p = product(id);
            if (qty > p.stock()) {
                throw new ShopException(HttpStatus.CONFLICT, "Only " + p.stock() + " of " + p.name() + " left.");
            }
            cart.put(id, qty);
        }
        return buildCart(me, "standard");
    }

    private Cart buildCart(User me, String shipping) {
        List<CartLine> lines = new ArrayList<>();
        long subtotal = 0;
        int count = 0;
        for (Map.Entry<Long, Integer> e : cartOf(me.username()).entrySet()) {
            Product p = products.get(e.getKey());
            if (p == null) continue;
            int qty = e.getValue();
            long line = p.priceCents() * qty;
            lines.add(new CartLine(p.id(), p.name(), p.emoji(), p.priceCents(), qty, line, p.stock()));
            subtotal += line;
            count += qty;
        }
        String method = "express".equals(shipping) ? "express" : "standard";
        long shippingCents = shippingFor(subtotal, method);
        long tax = taxFor(subtotal);
        return new Cart(lines, count, subtotal, method, shippingCents, tax, subtotal + shippingCents + tax);
    }

    private static long shippingFor(long subtotal, String method) {
        if ("express".equals(method)) return EXPRESS_SHIPPING_CENTS;
        return subtotal >= FREE_SHIPPING_CENTS ? 0L : STANDARD_SHIPPING_CENTS;
    }

    private static long taxFor(long subtotal) {
        return Math.round(subtotal * TAX_BASIS_POINTS / 10_000.0);
    }

    // ----- Checkout and orders -----

    synchronized Order placeOrder(User me, String key, CheckoutInput in) {
        String scoped = key == null || key.isBlank() ? null : me.username() + ":" + key;
        if (scoped != null && idempotency.containsKey(scoped)) {
            return orders.get(idempotency.get(scoped));   // retry of an order that already exists
        }

        Map<String, String> errs = new LinkedHashMap<>();
        if (in.fullName() == null || in.fullName().strip().length() < 2) {
            errs.put("fullName", "Enter the recipient's full name.");
        }
        if (in.address() == null || in.address().isBlank()) errs.put("address", "Enter a street address.");
        if (in.city() == null || in.city().isBlank()) errs.put("city", "Enter a city.");
        if (in.postalCode() == null || !in.postalCode().strip().matches("[A-Za-z0-9 -]{3,12}")) {
            errs.put("postalCode", "Enter a valid postal code.");
        }
        if (!errs.isEmpty()) {
            throw new ShopException(HttpStatus.BAD_REQUEST, "Please fix the highlighted fields.", errs);
        }

        LinkedHashMap<Long, Integer> cart = cartOf(me.username());
        if (cart.isEmpty()) {
            throw new ShopException(HttpStatus.BAD_REQUEST, "Your cart is empty.");
        }
        for (Map.Entry<Long, Integer> e : cart.entrySet()) {
            Product p = product(e.getKey());
            if (p.stock() < e.getValue()) {
                throw new ShopException(HttpStatus.CONFLICT,
                        "Only " + p.stock() + " of " + p.name() + " left. Update your cart and try again.");
            }
        }

        String method = "express".equals(in.shipping()) ? "express" : "standard";
        List<OrderLine> lines = new ArrayList<>();
        long subtotal = 0;
        for (Map.Entry<Long, Integer> e : cart.entrySet()) {
            Product p = products.get(e.getKey());
            int qty = e.getValue();
            lines.add(new OrderLine(p.id(), p.name(), p.emoji(), p.priceCents(), qty));
            subtotal += p.priceCents() * qty;
        }
        long shippingCents = shippingFor(subtotal, method);
        long tax = taxFor(subtotal);

        for (OrderLine l : lines) {
            Product p = products.get(l.productId());
            products.put(p.id(), withStock(p, p.stock() - l.qty()));
        }

        String id = "NS-" + nextOrderNo++;
        Instant now = Instant.now();
        List<StatusEvent> timeline = new ArrayList<>();
        timeline.add(new StatusEvent("PLACED", "Order received", now));
        String address = in.address().strip() + ", " + in.city().strip() + " " + in.postalCode().strip();

        Order order = new Order(id, me.username(), in.fullName().strip(), lines, subtotal, shippingCents, tax,
                subtotal + shippingCents + tax, address, method, "PLACED", timeline, now);
        orders.put(id, order);
        if (scoped != null) idempotency.put(scoped, id);
        cart.clear();
        return order;
    }

    synchronized List<Order> ordersFor(User me) {
        List<Order> out = new ArrayList<>();
        for (Order o : orders.values()) {
            if (o.owner().equals(me.username())) out.add(0, o);   // newest first
        }
        return out;
    }

    synchronized List<Order> allOrders(String status) {
        List<Order> out = new ArrayList<>();
        for (Order o : orders.values()) {
            if (status != null && !status.isBlank() && !o.status().equals(status)) continue;
            out.add(0, o);
        }
        return out;
    }

    synchronized Order orderFor(User me, String id) {
        Order o = orders.get(id);
        if (o == null || (!me.admin() && !o.owner().equals(me.username()))) {
            throw new ShopException(HttpStatus.NOT_FOUND, "We couldn't find that order.");
        }
        return o;
    }

    synchronized Order cancel(User me, String id) {
        Order o = orderFor(me, id);
        if (!o.status().equals("PLACED")) {
            throw new ShopException(HttpStatus.CONFLICT,
                    "This order has already been packed, so it can't be cancelled online.");
        }
        return move(o, "CANCELLED", "Cancelled by customer");
    }

    synchronized Order setStatus(String id, String target) {
        Order o = orders.get(id);
        if (o == null) {
            throw new ShopException(HttpStatus.NOT_FOUND, "We couldn't find that order.");
        }
        if (!NEXT.containsKey(target)) {
            throw new ShopException(HttpStatus.BAD_REQUEST, "Unknown order status.");
        }
        if (!NEXT.get(o.status()).contains(target)) {
            throw new ShopException(HttpStatus.CONFLICT,
                    "An order can't move from " + label(o.status()) + " to " + label(target) + ".");
        }
        return move(o, target, "Updated by store");
    }

    private Order move(Order o, String status, String note) {
        if (status.equals("CANCELLED")) {
            for (OrderLine l : o.items()) {
                Product p = products.get(l.productId());
                if (p != null) products.put(p.id(), withStock(p, p.stock() + l.qty()));
            }
        }
        List<StatusEvent> timeline = new ArrayList<>(o.timeline());
        timeline.add(new StatusEvent(status, note, Instant.now()));
        Order updated = new Order(o.id(), o.owner(), o.customerName(), o.items(), o.subtotalCents(),
                o.shippingCents(), o.taxCents(), o.totalCents(), o.address(), o.shipping(),
                status, timeline, o.placedAt());
        orders.put(o.id(), updated);
        return updated;
    }

    synchronized Stats stats() {
        long revenue = 0;
        int open = 0;
        for (Order o : orders.values()) {
            if (o.status().equals("CANCELLED")) continue;
            revenue += o.totalCents();
            if (!o.status().equals("DELIVERED")) open++;
        }
        int lowStock = 0;
        for (Product p : products.values()) {
            if (p.stock() <= 5) lowStock++;
        }
        return new Stats(revenue, orders.size(), open, lowStock);
    }

    private static String label(String s) {
        return s.charAt(0) + s.substring(1).toLowerCase(Locale.ROOT);
    }
}

// ============================================================
// REST API
// ============================================================

@RestController
@RequestMapping("/api")
class ShopController {

    private final ShopService shop;

    ShopController(ShopService shop) {
        this.shop = shop;
    }

    // ----- Account -----

    @PostMapping("/auth/login")
    Map<String, Object> login(@RequestBody LoginInput in) {
        String username = clean(in.username()).toLowerCase(Locale.ROOT);
        String password = in.password() == null ? "" : in.password();
        if (username.isEmpty() || password.isEmpty()) {
            throw new ShopException(HttpStatus.BAD_REQUEST, "Enter your username and password.");
        }
        String token = shop.login(username, password);
        return Map.of("token", token, "user", view(shop.userFor(token)));
    }

    @PostMapping("/auth/register")
    ResponseEntity<Map<String, Object>> register(@RequestBody RegisterInput in) {
        String token = shop.register(
                clean(in.name()),
                clean(in.username()).toLowerCase(Locale.ROOT),
                in.password() == null ? "" : in.password());
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(Map.of("token", token, "user", view(shop.userFor(token))));
    }

    @PostMapping("/auth/logout")
    Map<String, String> logout(@RequestHeader(value = "Authorization", required = false) String auth) {
        shop.logout(tokenOf(auth));
        return Map.of("status", "ok");
    }

    @GetMapping("/me")
    Me meInfo(@RequestHeader(value = "Authorization", required = false) String auth) {
        return view(shop.userFor(tokenOf(auth)));
    }

    // ----- Catalog -----

    @GetMapping("/products")
    List<Product> products(@RequestParam(name = "q", defaultValue = "") String q,
                           @RequestParam(name = "category", defaultValue = "") String category,
                           @RequestParam(name = "sort", defaultValue = "featured") String sort) {
        return shop.products(q, category, sort);
    }

    @GetMapping("/products/{id}")
    Product product(@PathVariable("id") long id) {
        return shop.product(id);
    }

    // ----- Cart -----

    @GetMapping("/cart")
    Cart cart(@RequestHeader(value = "Authorization", required = false) String auth,
              @RequestParam(name = "shipping", defaultValue = "standard") String shipping) {
        return shop.cart(shop.userFor(tokenOf(auth)), shipping);
    }

    @PostMapping("/cart/items/{id}")
    Cart add(@RequestHeader(value = "Authorization", required = false) String auth,
             @PathVariable("id") long id,
             @RequestParam(name = "qty", defaultValue = "1") int qty) {
        return shop.addToCart(shop.userFor(tokenOf(auth)), id, qty);
    }

    @PutMapping("/cart/items/{id}")
    Cart setQty(@RequestHeader(value = "Authorization", required = false) String auth,
                @PathVariable("id") long id,
                @RequestBody QtyInput in) {
        int qty = in.qty() == null ? -1 : in.qty();
        return shop.setQty(shop.userFor(tokenOf(auth)), id, qty);
    }

    // ----- Orders -----

    @PostMapping("/orders")
    ResponseEntity<Order> checkout(@RequestHeader(value = "Authorization", required = false) String auth,
                                   @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                   @RequestBody CheckoutInput in) {
        Order order = shop.placeOrder(shop.userFor(tokenOf(auth)), key, in);
        return ResponseEntity.status(HttpStatus.CREATED).body(order);
    }

    @GetMapping("/orders")
    List<Order> myOrders(@RequestHeader(value = "Authorization", required = false) String auth) {
        return shop.ordersFor(shop.userFor(tokenOf(auth)));
    }

    @GetMapping("/orders/{id}")
    Order order(@RequestHeader(value = "Authorization", required = false) String auth,
                @PathVariable("id") String id) {
        return shop.orderFor(shop.userFor(tokenOf(auth)), id);
    }

    @PostMapping("/orders/{id}/cancel")
    Order cancel(@RequestHeader(value = "Authorization", required = false) String auth,
                 @PathVariable("id") String id) {
        return shop.cancel(shop.userFor(tokenOf(auth)), id);
    }

    // ----- Admin -----

    @GetMapping("/admin/stats")
    Stats stats(@RequestHeader(value = "Authorization", required = false) String auth) {
        shop.adminFor(tokenOf(auth));
        return shop.stats();
    }

    @GetMapping("/admin/orders")
    List<Order> allOrders(@RequestHeader(value = "Authorization", required = false) String auth,
                          @RequestParam(name = "status", defaultValue = "") String status) {
        shop.adminFor(tokenOf(auth));
        return shop.allOrders(status);
    }

    @PostMapping("/admin/orders/{id}/status")
    Order setStatus(@RequestHeader(value = "Authorization", required = false) String auth,
                    @PathVariable("id") String id,
                    @RequestBody StatusInput in) {
        shop.adminFor(tokenOf(auth));
        return shop.setStatus(id, clean(in.status()).toUpperCase(Locale.ROOT));
    }

    @PostMapping("/admin/products")
    ResponseEntity<Product> createProduct(@RequestHeader(value = "Authorization", required = false) String auth,
                                          @RequestBody ProductInput in) {
        shop.adminFor(tokenOf(auth));
        return ResponseEntity.status(HttpStatus.CREATED).body(shop.createProduct(in));
    }

    @PutMapping("/admin/products/{id}")
    Product updateProduct(@RequestHeader(value = "Authorization", required = false) String auth,
                          @PathVariable("id") long id,
                          @RequestBody ProductInput in) {
        shop.adminFor(tokenOf(auth));
        return shop.updateProduct(id, in);
    }

    // ----- Helpers -----

    private static Me view(User u) {
        return new Me(u.username(), u.name(), u.admin());
    }

    private static String clean(String s) {
        return s == null ? "" : s.strip();
    }

    private static String tokenOf(String auth) {
        if (auth == null || !auth.startsWith("Bearer ")) return null;
        return auth.substring(7).trim();
    }
}

@RestControllerAdvice
class ApiErrors {

    @ExceptionHandler(ShopException.class)
    ResponseEntity<Map<String, Object>> handle(ShopException ex) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", ex.getMessage());
        body.put("fields", ex.fields);
        return ResponseEntity.status(ex.status).body(body);
    }
}

// ============================================================
// Frontend (served at "/")
// ============================================================

@Controller
class PageController {

    @GetMapping(value = "/", produces = MediaType.TEXT_HTML_VALUE)
    @ResponseBody
    String index() {
        return PAGE;
    }

    static final String PAGE = """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>NovaShop · Shop, order, and manage</title>
<script>
  (function () {
    var t = localStorage.getItem("ns.theme");
    if (t) document.documentElement.dataset.theme = t;
  })();
</script>
<style>
  :root {
    --bg: #f6f6f4; --surface: #ffffff; --soft: #f2f3f5;
    --text: #111827; --muted: #6b7280; --line: #e5e7eb;
    --accent: #e4572e; --accent-h: #c94822;
    --ok: #15803d; --warn: #b45309; --bad: #b91c1c; --r: 16px;
    color-scheme: light;
  }
  @media (prefers-color-scheme: dark) {
    :root:not([data-theme=light]) {
      --bg: #0f1115; --surface: #171a21; --soft: #1e222b;
      --text: #f3f4f6; --muted: #9ca3af; --line: #262b36;
      --accent: #ff7a4d; --accent-h: #ff9470;
      --ok: #4ade80; --warn: #fbbf24; --bad: #f87171; color-scheme: dark;
    }
  }
  :root[data-theme=dark] {
    --bg: #0f1115; --surface: #171a21; --soft: #1e222b;
    --text: #f3f4f6; --muted: #9ca3af; --line: #262b36;
    --accent: #ff7a4d; --accent-h: #ff9470;
    --ok: #4ade80; --warn: #fbbf24; --bad: #f87171; color-scheme: dark;
  }

  * { box-sizing: border-box; }
  [hidden] { display: none !important; }
  body { margin: 0; font-family: system-ui, -apple-system, "Segoe UI", Roboto, sans-serif;
    background: var(--bg); color: var(--text); line-height: 1.5; }
  h1, h2, h3 { margin: 0 0 12px; letter-spacing: -.01em; }
  h1 { font-size: 1.7rem; } h2 { font-size: 1.1rem; } h3 { font-size: 1rem; margin: 0; }
  a { color: inherit; }
  button, input, select, textarea { font: inherit; color: inherit; }
  button { cursor: pointer; }
  button:disabled { opacity: .5; cursor: not-allowed; }
  input, select, textarea { width: 100%; height: 44px; padding: 0 12px; border: 1px solid var(--line);
    border-radius: 12px; background: var(--surface); }
  textarea { height: auto; padding: 10px 12px; }
  input:focus, select:focus, textarea:focus { outline: none; border-color: var(--accent);
    box-shadow: 0 0 0 3px rgba(228,87,46,.2); }
  :focus-visible { outline: 3px solid var(--accent); outline-offset: 2px; }
  .muted { color: var(--muted); } .bad { color: var(--bad); } .warn { color: var(--warn); } .ok { color: var(--ok); }
  .err { display: block; color: var(--bad); font-size: .85rem; }
  .err:empty { display: none; }
  .card { background: var(--surface); border: 1px solid var(--line); border-radius: var(--r); padding: 22px; }
  .stack { display: grid; gap: 18px; align-content: start; }
  .row { display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap; }
  .row.gap { justify-content: flex-start; }
  .end { justify-content: flex-end; }
  .grow { flex: 1; min-width: 0; }
  .field { display: grid; gap: 6px; font-weight: 600; font-size: .92rem; }
  .grid2 { display: grid; grid-template-columns: 1fr 1fr; gap: 14px; }
  .span { grid-column: 1 / -1; }
  .sr { position: absolute; width: 1px; height: 1px; overflow: hidden; clip: rect(0 0 0 0); }
  .small { font-size: .85rem; }

  .btn { height: 44px; padding: 0 18px; border-radius: 12px; border: 1px solid transparent; font-weight: 650;
    display: inline-flex; align-items: center; justify-content: center; gap: 8px; text-decoration: none; cursor: pointer; }
  .btn.accent { background: var(--accent); color: #fff; }
  .btn.accent:hover:not(:disabled) { background: var(--accent-h); }
  .btn.ghost { background: transparent; border-color: var(--line); }
  .btn.ghost:hover:not(:disabled) { background: var(--soft); }
  .btn.sm { height: 34px; padding: 0 12px; font-size: .9rem; border-radius: 10px; }
  .btn.lg { height: 52px; font-size: 1.02rem; }
  .block { width: 100%; }
  .link { background: none; border: 0; color: var(--accent); font-weight: 600; padding: 4px 6px; border-radius: 8px; }

  .promo { background: #111827; color: #f9fafb; text-align: center; font-size: .85rem; padding: 8px; }
  .top { background: var(--surface); border-bottom: 1px solid var(--line); position: sticky; top: 0; z-index: 30; }
  .bar { max-width: 1200px; margin: 0 auto; display: flex; align-items: center; gap: 16px; padding: 12px 20px; flex-wrap: wrap; }
  .logo { font-weight: 800; font-size: 1.2rem; text-decoration: none; }
  .logo b { color: var(--accent); }
  .search { flex: 1; display: flex; min-width: 200px; max-width: 560px; }
  .search input { border-radius: 12px 0 0 12px; border-right: 0; }
  .search button { height: 44px; padding: 0 18px; border: 0; border-radius: 0 12px 12px 0;
    background: var(--text); color: var(--bg); font-weight: 650; }
  .nav { margin-left: auto; display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
  .nav a, .nav button { padding: 8px 10px; border-radius: 10px; text-decoration: none; font-weight: 600;
    background: none; border: 0; }
  .nav a:hover, .nav button:hover { background: var(--soft); }
  .cartlink { border: 1px solid var(--line) !important; display: inline-flex !important; gap: 6px; align-items: center; }
  .cnt { background: var(--accent); color: #fff; border-radius: 999px; padding: 0 7px; font-size: .78rem; font-weight: 800; }
  .cats { max-width: 1200px; margin: 0 auto; padding: 0 20px; display: flex; gap: 4px; overflow-x: auto;
    border-top: 1px solid var(--line); }
  .cats a { padding: 10px 12px; text-decoration: none; color: var(--muted); font-weight: 600; white-space: nowrap;
    border-bottom: 2px solid transparent; }
  .cats a.on { color: var(--text); border-bottom-color: var(--accent); }

  .page { max-width: 1200px; margin: 0 auto; padding: 24px 20px 60px; min-height: 60vh; }
  .head { margin-bottom: 18px; }
  .crumbs { color: var(--muted); font-size: .9rem; margin-bottom: 14px; }
  .crumbs a { text-decoration: none; }
  .two { display: grid; grid-template-columns: 1fr 360px; gap: 22px; align-items: start; }
  .sticky { position: sticky; top: 150px; }
  .empty { text-align: center; display: grid; justify-items: center; gap: 8px; padding: 48px 20px; }
  .big-icon { font-size: 2.6rem; }
  .banner { background: #dcfce7; color: #166534; border-radius: 14px; padding: 14px 18px; margin-bottom: 16px; font-weight: 600; }
  .foot { border-top: 1px solid var(--line); background: var(--surface); padding: 20px; text-align: center;
    color: var(--muted); font-size: .9rem; }

  .hero { display: flex; justify-content: space-between; align-items: center; gap: 24px; flex-wrap: wrap;
    background: linear-gradient(120deg, #111827, #374151); color: #f9fafb; border-radius: 22px; padding: 40px; margin-bottom: 26px; }
  .hero h2 { font-size: clamp(1.6rem, 3vw, 2.3rem); margin: 6px 0 10px; }
  .hero p { color: #d1d5db; max-width: 520px; }
  .eyebrow { color: #fcd34d; font-weight: 600; margin: 0; }
  .hero-art { font-size: 3.2rem; letter-spacing: 6px; }

  .grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(220px, 1fr)); gap: 18px; }
  .pcard { background: var(--surface); border: 1px solid var(--line); border-radius: var(--r); overflow: hidden;
    display: flex; flex-direction: column; transition: transform .15s, box-shadow .15s; }
  .pcard:hover { transform: translateY(-2px); box-shadow: 0 14px 30px rgba(0,0,0,.08); }
  .pimg { height: 170px; display: grid; place-items: center; font-size: 4.2rem; text-decoration: none; position: relative; overflow: hidden; }
  .photo { display: block; width: 100%; height: 100%; object-fit: cover; }
  .fallback { display: none; position: absolute; inset: 0; place-items: center; font-size: inherit; }
  .pdp-img, .cthumb, .othumb, .thumb { position: relative; overflow: hidden; }
  .badge { position: absolute; top: 10px; left: 10px; font-style: normal; background: #111827; color: #fff;
    font-size: .72rem; font-weight: 700; padding: 4px 9px; border-radius: 999px; }
  .pbody { padding: 14px; display: grid; gap: 6px; align-content: start; }
  .pbody h3 a { text-decoration: none; }
  .pbody h3 a:hover { text-decoration: underline; }
  .cat { color: var(--muted); text-transform: uppercase; font-size: .75rem; letter-spacing: .05em; font-weight: 600; }
  .stars { color: #f59e0b; letter-spacing: 1px; }
  .price { font-weight: 750; font-variant-numeric: tabular-nums; }
  .t0 { background: linear-gradient(135deg, #fde68a, #fdba74); color: #111827; }
  .t1 { background: linear-gradient(135deg, #a7f3d0, #67e8f9); color: #111827; }
  .t2 { background: linear-gradient(135deg, #ddd6fe, #f9a8d4); color: #111827; }
  .t3 { background: linear-gradient(135deg, #bfdbfe, #c7d2fe); color: #111827; }
  .t4 { background: linear-gradient(135deg, #e5e7eb, #fecaca); color: #111827; }

  .pdp { display: grid; grid-template-columns: 1.1fr 1fr; gap: 36px; align-items: start; }
  .pdp-img { height: 420px; border-radius: 22px; display: grid; place-items: center; font-size: 8rem; overflow: hidden; }
  .buy { margin: 8px 0; }
  .qty { display: inline-flex; border: 1px solid var(--line); border-radius: 12px; overflow: hidden; background: var(--surface); }
  .qty button { width: 44px; height: 44px; border: 0; background: var(--soft); font-size: 1.1rem; }
  .qty input { width: 56px; height: 44px; border: 0; border-radius: 0; text-align: center; font-weight: 650; }
  .qty.sm button { width: 34px; height: 34px; }
  .qty.sm span { min-width: 40px; line-height: 34px; text-align: center; font-weight: 650; display: inline-block; }
  .perks { list-style: none; padding: 14px 0 0; margin: 0; border-top: 1px solid var(--line);
    display: grid; gap: 6px; color: var(--muted); font-size: .93rem; }

  .clist { list-style: none; margin: 0; padding: 0; }
  .cline { display: grid; grid-template-columns: 96px 1fr auto; gap: 16px; align-items: center;
    padding: 18px 0; border-bottom: 1px solid var(--line); }
  .cline:first-child { padding-top: 0; }
  .cline:last-child { border-bottom: 0; padding-bottom: 0; }
  .cthumb { width: 96px; height: 96px; border-radius: 14px; display: grid; place-items: center; font-size: 2.6rem; text-decoration: none; }
  .cname { font-weight: 650; text-decoration: none; }
  .totals { margin: 0 0 14px; display: grid; gap: 2px; }
  .totals div { display: flex; justify-content: space-between; padding: 7px 0; }
  .totals dt { color: var(--muted); }
  .totals dd { margin: 0; font-weight: 600; font-variant-numeric: tabular-nums; }
  .totals .grand { border-top: 1px solid var(--line); margin-top: 6px; padding-top: 12px; font-size: 1.08rem; }
  .totals .grand dt { color: var(--text); font-weight: 700; }
  .hint { font-size: .85rem; color: var(--muted); margin: 0 0 12px; }
  .mini { list-style: none; padding: 0; margin: 0 0 12px; display: grid; gap: 8px; font-size: .92rem; }
  .mini li { display: flex; justify-content: space-between; gap: 12px; }
  .ship { display: grid; gap: 10px; }
  .opt { display: flex; align-items: center; gap: 12px; border: 1px solid var(--line); border-radius: 14px; padding: 14px; cursor: pointer; }
  .opt:has(input:checked) { border-color: var(--accent); box-shadow: 0 0 0 3px rgba(228,87,46,.15); }
  .opt input { width: 18px; height: 18px; accent-color: var(--accent); flex: none; padding: 0; }
  .opt span { flex: 1; display: grid; }

  .list { padding: 8px 22px; }
  .orow { display: flex; align-items: center; gap: 16px; padding: 16px 0; border-bottom: 1px solid var(--line); text-decoration: none; }
  .orow:last-child { border-bottom: 0; }
  .track { list-style: none; padding: 0; margin: 14px 0 4px; display: grid; grid-template-columns: repeat(4, 1fr); gap: 6px; }
  .track li { text-align: center; color: var(--muted); font-size: .9rem; }
  .track li .dot { display: block; width: 16px; height: 16px; border-radius: 50%; background: var(--line); margin: 0 auto 8px; }
  .track li.on { color: var(--text); font-weight: 600; }
  .track li.on .dot { background: var(--accent); }
  .oline { display: flex; gap: 12px; align-items: center; padding: 8px 0; }
  .othumb { width: 52px; height: 52px; border-radius: 12px; display: grid; place-items: center; font-size: 1.6rem; }
  .olist, .events { list-style: none; padding: 0; margin: 0; display: grid; gap: 12px; }
  .events li { font-size: .95rem; }
  .pill { display: inline-block; padding: 3px 10px; border-radius: 999px; font-size: .78rem; font-weight: 700; white-space: nowrap; }
  .pill.placed { background: #dbeafe; color: #1e40af; }
  .pill.packed { background: #fef3c7; color: #92400e; }
  .pill.shipped { background: #e0e7ff; color: #3730a3; }
  .pill.delivered { background: #dcfce7; color: #166534; }
  .pill.cancelled { background: #fee2e2; color: #991b1b; }

  .auth { max-width: 440px; margin: 30px auto; }
  .demo { display: flex; justify-content: center; gap: 10px; flex-wrap: wrap; }
  .fine { text-align: center; font-size: .9rem; color: var(--muted); margin: 0; }

  .admin-head { margin-bottom: 18px; }
  .tabs { display: flex; gap: 4px; background: var(--soft); padding: 4px; border-radius: 12px; }
  .tabs a { padding: 8px 14px; border-radius: 9px; text-decoration: none; font-weight: 600; color: var(--muted); }
  .tabs a.on { background: var(--surface); color: var(--text); }
  .stats { display: grid; grid-template-columns: repeat(auto-fit, minmax(190px, 1fr)); gap: 16px; margin-bottom: 20px; }
  .stat { display: grid; gap: 4px; }
  .stat strong { font-size: 1.7rem; font-variant-numeric: tabular-nums; }
  .scroll { overflow-x: auto; }
  table { width: 100%; border-collapse: collapse; font-size: .93rem; background: var(--surface); }
  th, td { text-align: left; padding: 12px 10px; border-bottom: 1px solid var(--line); vertical-align: middle; }
  th { font-size: .76rem; text-transform: uppercase; letter-spacing: .05em; color: var(--muted); }
  .num { width: 110px; height: 36px; }
  .prod { display: flex; gap: 12px; align-items: center; }
  .thumb { width: 40px; height: 40px; border-radius: 10px; display: grid; place-items: center; font-size: 1.3rem; flex: none; }
  .admin-row select { width: auto; min-width: 140px; height: 34px; border-radius: 10px; }

  .modal { position: fixed; inset: 0; background: rgba(10,12,18,.5); display: grid; place-items: center; padding: 20px; z-index: 60; }
  .dialog { width: min(560px, 100%); max-height: 92vh; overflow: auto; background: var(--surface);
    border-radius: 20px; padding: 24px; box-shadow: 0 30px 80px rgba(0,0,0,.35); }
  .toasts { position: fixed; right: 20px; bottom: 20px; display: grid; gap: 10px; z-index: 90; width: min(360px, calc(100% - 40px)); }
  .toast { background: var(--text); color: var(--bg); padding: 12px 16px; border-radius: 14px;
    box-shadow: 0 12px 30px rgba(0,0,0,.25); animation: rise .25s ease; }
  .toast.success { background: var(--ok); color: #fff; }
  .toast.error { background: var(--bad); color: #fff; }
  .toast.out { opacity: 0; transition: opacity .35s; }
  .grid-skel { display: grid; grid-template-columns: repeat(auto-fill, minmax(220px, 1fr)); gap: 18px; }
  .sk { height: 300px; border-radius: 16px; background: var(--soft); animation: pulse 1.2s infinite; }

  @keyframes rise { from { opacity: 0; transform: translateY(12px); } }
  @keyframes pulse { 50% { opacity: .5; } }
  @media (prefers-reduced-motion: reduce) {
    *, *::before, *::after { animation: none !important; transition: none !important; }
  }
  @media (max-width: 860px) {
    .two { grid-template-columns: 1fr; }
    .sticky { position: static; }
    .grid2 { grid-template-columns: 1fr; }
    .pdp { grid-template-columns: 1fr; }
    .pdp-img { height: 280px; font-size: 5rem; }
    .hero { padding: 26px; }
    .hero-art { display: none; }
  }
  @media (max-width: 560px) {
    .cline { grid-template-columns: 72px 1fr; }
    .cline .cline-total { grid-column: 2; }
    .cthumb { width: 72px; height: 72px; font-size: 2rem; }
    .search { order: 3; max-width: none; flex-basis: 100%; }
  }
</style>
</head>
<body>

<div class="promo">Free standard shipping on orders over $50 · 30-day returns · Secure checkout</div>

<header class="top">
  <div class="bar">
    <a class="logo" href="#/shop">Nova<b>Shop</b></a>
    <form id="search" class="search" role="search">
      <label class="sr" for="q">Search products</label>
      <input id="q" name="q" type="search" placeholder="Search headphones, mugs, books…" autocomplete="off">
      <button type="submit">Search</button>
    </form>
    <nav class="nav" aria-label="Account">
      <a id="n-orders" href="#/orders" hidden>Orders</a>
      <a id="n-admin" href="#/admin" hidden>Dashboard</a>
      <a id="n-acct" href="#/login">Sign in</a>
      <button id="n-out" type="button" hidden>Sign out</button>
      <button id="theme" type="button" aria-label="Toggle dark mode" title="Toggle dark mode">◐</button>
      <a id="n-cart" class="cartlink" href="#/cart">Cart <span id="cart-n" class="cnt" hidden>0</span></a>
    </nav>
  </div>
  <nav class="cats" id="cats" aria-label="Categories"></nav>
</header>

<main id="main" class="page"></main>

<footer class="foot">© 2026 NovaShop · Demo store for learning. No real payments are processed.</footer>

<div id="modal" class="modal" hidden>
  <div id="dialog" class="dialog" role="dialog" aria-modal="true"></div>
</div>

<div id="toasts" class="toasts" aria-live="polite"></div>

<script>
const API = "/api";
const $ = (s, root = document) => root.querySelector(s);
const esc = (v) => String(v ?? "").replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
const usd = (c) => (c / 100).toLocaleString("en-US", { style: "currency", currency: "USD" });
const label = (s) => s.charAt(0) + s.slice(1).toLowerCase();
const tone = (s) => "t" + (String(s).split("").reduce((a, ch) => a + ch.charCodeAt(0), 0) % 5);
const fmtDate = (iso) => new Date(iso).toLocaleDateString([], { month: "short", day: "numeric", year: "numeric" });
const fmtTime = (iso) => new Date(iso).toLocaleString([], { month: "short", day: "numeric", hour: "numeric", minute: "2-digit" });
const stars = (r) => (r > 0 ? "★".repeat(Math.round(r)) + "☆".repeat(5 - Math.round(r)) : "New");
const pill = (s) => `<span class="pill ${s.toLowerCase()}">${label(s)}</span>`;
const qs = (o) => new URLSearchParams(Object.entries(o).filter(([, v]) => v !== "" && v != null)).toString();
const emptyBox = (icon, title, text, href, cta) =>
  `<div class="card empty"><div class="big-icon" aria-hidden="true">${icon}</div><h2>${title}</h2>
   <p class="muted">${text}</p><a class="btn accent" href="${href}">${cta}</a></div>`;
// Real product photographs hosted on the Unsplash image CDN.
// Each seeded product has its own matching photo; new admin products use the emoji fallback.
const PRODUCT_PHOTOS = {
  1: "https://images.unsplash.com/photo-1505740420928-5e560c06d30e",
  2: "https://images.unsplash.com/photo-1523275335684-37898b6baf30",
  3: "https://images.unsplash.com/photo-1587829741301-dc798b83add3",
  4: "https://images.unsplash.com/photo-1507473885765-e6ed057f782c",
  5: "https://images.unsplash.com/photo-1495474472287-4d71bcdd2085",
  6: "https://images.unsplash.com/photo-1553062407-98eeb64c6a62",
  7: "https://images.unsplash.com/photo-1542291026-7eec264c27ff",
  8: "https://images.unsplash.com/photo-1544947950-fa07a98d237f",
  9: "https://images.unsplash.com/photo-1608248543803-ba4f8c70ae0b",
  10: "https://images.unsplash.com/photo-1485955900006-10f4d324d411",
  11: "https://images.unsplash.com/photo-1518611012118-696072aa579a",
  12: "https://images.unsplash.com/photo-1602143407151-7111542de6e8"
};
const photo = (p, w = 640, h = 480) => {
  const base = PRODUCT_PHOTOS[p.id];
  if (!base) return `<span class="fallback" style="display:grid" aria-hidden="true">${esc(p.emoji)}</span>`;
  const src = `${base}?auto=format&fit=crop&w=${w}&h=${h}&q=85`;
  return `<img class="photo" src="${src}" alt="${esc(p.name)}" loading="lazy"
    onload="this.nextElementSibling.style.display='none'"
    onerror="this.style.display='none';this.nextElementSibling.style.display='grid'">` +
    `<span class="fallback" aria-hidden="true">${esc(p.emoji)}</span>`;
};
const STEPS = ["PLACED", "PACKED", "SHIPPED", "DELIVERED"];
const NEXT = { PLACED: ["PACKED", "CANCELLED"], PACKED: ["SHIPPED", "CANCELLED"], SHIPPED: ["DELIVERED"], DELIVERED: [], CANCELLED: [] };
const PROTECTED = ["cart", "checkout", "orders", "order", "admin"];

const state = {
  token: localStorage.getItem("ns.token"),
  user: null, categories: [], products: [],
  redirect: null, seq: 0, checkoutKey: null, lastFocus: null,
};

/* ---------- Routing ---------- */
function route() {
  let raw = location.hash.slice(1);
  if (raw.startsWith("/")) raw = raw.slice(1);
  const [path, query = ""] = raw.split("?");
  const parts = path.split("/").filter(Boolean);
  return { name: parts[0] || "shop", id: parts[1] ? decodeURIComponent(parts[1]) : "", params: new URLSearchParams(query) };
}

function go(hash) {
  if (location.hash === hash) render();
  else location.hash = hash;
}

/* ---------- API ---------- */
async function api(path, opts = {}) {
  const { method = "GET", body, headers = {}, auth = true } = opts;
  const h = { ...headers };
  if (body !== undefined) h["Content-Type"] = "application/json";
  if (auth && state.token) h["Authorization"] = "Bearer " + state.token;

  let res;
  try {
    res = await fetch(API + path, { method, headers: h, body: body === undefined ? undefined : JSON.stringify(body) });
  } catch {
    throw new Error("Can't reach NovaShop. Check your connection and try again.");
  }
  const data = await res.json().catch(() => ({}));
  if (res.status === 401 && auth && state.token) {
    await signOut(true);
    throw new Error("Your session has ended. Please sign in again.");
  }
  if (!res.ok) {
    const err = new Error(data.error || "Something went wrong. Please try again.");
    err.status = res.status;
    err.fields = data.fields || {};
    throw err;
  }
  return data;
}

/* ---------- UI helpers ---------- */
function toast(msg, type = "info") {
  const el = document.createElement("div");
  el.className = "toast " + type;
  el.setAttribute("role", type === "error" ? "alert" : "status");
  el.textContent = msg;
  $("#toasts").append(el);
  setTimeout(() => el.classList.add("out"), 3400);
  setTimeout(() => el.remove(), 3900);
}

function setBusy(btn, busy, text) {
  if (!btn) return;
  if (busy) {
    btn.dataset.idle = btn.dataset.idle || btn.textContent;
    btn.textContent = text;
    btn.disabled = true;
  } else {
    btn.textContent = btn.dataset.idle || btn.textContent;
    btn.disabled = false;
    delete btn.dataset.idle;
  }
}

function setErrs(form, errs) {
  form.querySelectorAll("[data-err]").forEach((el) => {
    el.textContent = errs[el.dataset.err] || "";
  });
}

function setCartCount(n) {
  const el = $("#cart-n");
  el.hidden = !n;
  el.textContent = String(n);
}

async function refreshCartCount() {
  if (!state.user) return setCartCount(0);
  try { setCartCount((await api("/cart")).count); } catch { /* ignore */ }
}

function openDialog(html) {
  state.lastFocus = document.activeElement;
  $("#dialog").innerHTML = html;
  $("#modal").hidden = false;
  const first = $("#dialog").querySelector("input, select, textarea, button");
  if (first) first.focus();
}

function closeDialog() {
  $("#modal").hidden = true;
  $("#dialog").innerHTML = "";
  if (state.lastFocus && state.lastFocus.focus) state.lastFocus.focus();
}

function toggleTheme() {
  const current = document.documentElement.dataset.theme
    || (matchMedia("(prefers-color-scheme: dark)").matches ? "dark" : "light");
  const next = current === "dark" ? "light" : "dark";
  document.documentElement.dataset.theme = next;
  localStorage.setItem("ns.theme", next);
}

/* ---------- Header and session ---------- */
function renderHeader() {
  const u = state.user;
  const r = route();
  const active = r.name === "shop" ? r.params.get("category") || "" : null;
  $("#n-acct").textContent = u ? "Hi, " + u.name.split(" ")[0] : "Sign in";
  $("#n-acct").href = u ? "#/orders" : "#/login";
  $("#n-orders").hidden = !u;
  $("#n-admin").hidden = !(u && u.admin);
  $("#n-out").hidden = !u;
  $("#cats").innerHTML = ["", ...state.categories].map((c) =>
    `<a href="#/shop${c ? "?" + qs({ category: c }) : ""}" class="${active === c ? "on" : ""}">${esc(c || "All")}</a>`
  ).join("");
}

async function startSession(data) {
  state.token = data.token;
  localStorage.setItem("ns.token", data.token);
  state.user = data.user;
  toast(`Welcome, ${data.user.name.split(" ")[0]}!`, "success");
  await refreshCartCount();
  const next = state.redirect || "#/shop";
  state.redirect = null;
  go(next);
}

async function signOut(expired = false) {
  if (state.token && !expired) {
    try { await api("/auth/logout", { method: "POST" }); } catch { /* ignore */ }
  }
  localStorage.removeItem("ns.token");
  state.token = null;
  state.user = null;
  setCartCount(0);
  if (expired) toast("Your session ended. Please sign in again.", "info");
  if (PROTECTED.includes(route().name)) go("#/login");
  else render();
}

/* ---------- Router and rendering ---------- */
async function render() {
  const seq = ++state.seq;
  const r = route();

  if (PROTECTED.includes(r.name) && !state.user) {
    state.redirect = location.hash || "#/shop";
    return go("#/login");
  }
  if (r.name === "admin" && !state.user.admin) {
    toast("That page is for store admins.", "error");
    return go("#/shop");
  }
  if ((r.name === "login" || r.name === "register") && state.user) return go("#/shop");

  renderHeader();
  const main = $("#main");
  main.innerHTML = '<div class="grid-skel">' + '<div class="sk"></div>'.repeat(4) + "</div>";

  const views = {
    shop: viewShop, product: viewProduct, cart: viewCart, checkout: viewCheckout,
    orders: viewOrders, order: viewOrder, login: viewLogin, register: viewRegister, admin: viewAdmin,
  };
  try {
    const html = await (views[r.name] || viewShop)(r);
    if (seq === state.seq) main.innerHTML = html;
  } catch (err) {
    if (seq === state.seq) {
      main.innerHTML = `<div class="card empty"><h1 id="title" tabindex="-1">Something went wrong</h1>
        <p class="muted">${esc(err.message)}</p><button class="btn ghost" data-retry>Try again</button></div>`;
    }
  }
  if (seq === state.seq) {
    window.scrollTo(0, 0);
    const t = $("#title");
    if (t) t.focus({ preventScroll: true });
  }
}

function card(p) {
  const out = p.stock === 0;
  const low = !out && p.stock <= 5;
  return `
    <article class="pcard">
      <a class="pimg ${tone(p.category)}" href="#/product/${p.id}" aria-label="View ${esc(p.name)}">
        ${photo(p)}
        ${p.badge ? `<em class="badge">${esc(p.badge)}</em>` : ""}
      </a>
      <div class="pbody">
        <small class="cat">${esc(p.category)}</small>
        <h3><a href="#/product/${p.id}">${esc(p.name)}</a></h3>
        <span class="stars" aria-label="${p.rating ? p.rating.toFixed(1) + " out of 5" : "New arrival"}">${stars(p.rating)}</span>
        <div class="row">
          <strong class="price">${usd(p.priceCents)}</strong>
          <button class="btn sm accent" data-add="${p.id}" ${out ? "disabled" : ""}>${out ? "Sold out" : "Add"}</button>
        </div>
        <small class="${out ? "bad" : low ? "warn" : "ok"}">${out ? "Out of stock" : low ? `Only ${p.stock} left` : "In stock"}</small>
      </div>
    </article>`;
}

function totals(c, hint = false) {
  const needMore = hint && c.shipping === "standard" && c.subtotalCents < 5000;
  return `
    <dl class="totals">
      <div><dt>Subtotal</dt><dd>${usd(c.subtotalCents)}</dd></div>
      <div><dt>Shipping</dt><dd>${c.shippingCents === 0 ? "Free" : usd(c.shippingCents)}</dd></div>
      <div><dt>Estimated tax</dt><dd>${usd(c.taxCents)}</dd></div>
      <div class="grand"><dt>Total</dt><dd>${usd(c.totalCents)}</dd></div>
    </dl>
    ${needMore ? `<p class="hint">Add ${usd(5000 - c.subtotalCents)} for free standard shipping.</p>` : ""}`;
}

/* ---------- Shop ---------- */
async function viewShop(r) {
  const q = r.params.get("q") || "";
  const category = r.params.get("category") || "";
  const sort = r.params.get("sort") || "featured";
  const list = await api("/products?" + qs({ q, category, sort }), { auth: false });

  const hero = !q && !category ? `
    <section class="hero">
      <div>
        <p class="eyebrow">New season</p>
        <h2>Everyday essentials, thoughtfully priced</h2>
        <p>Audio, home, fitness and more. Free standard shipping over $50.</p>
        <a class="btn accent" href="#/shop?sort=rating">Shop top rated</a>
      </div>
      <div class="hero-art" aria-hidden="true">🎧 ☕ 🌿</div>
    </section>` : "";

  const title = q ? `Results for “${esc(q)}”` : category ? esc(category) : "All products";
  const options = [["featured", "Featured"], ["price-asc", "Price: low to high"],
    ["price-desc", "Price: high to low"], ["rating", "Top rated"]];
  const sortBox = `<label class="field" style="grid-auto-flow:column;align-items:center">Sort by
    <select id="sort" style="width:auto;min-width:200px">
      ${options.map(([v, t]) => `<option value="${v}"${v === sort ? " selected" : ""}>${t}</option>`).join("")}
    </select></label>`;
  const grid = list.length
    ? `<div class="grid">${list.map(card).join("")}</div>`
    : emptyBox("🔍", "No products match", "Try another word or browse all categories.", "#/shop", "Browse all");

  return hero + `<div class="row head"><h1 id="title" tabindex="-1">${title}</h1>${sortBox}</div>` + grid;
}

/* ---------- Product ---------- */
async function viewProduct(r) {
  const p = await api("/products/" + encodeURIComponent(r.id), { auth: false });
  const out = p.stock === 0;
  const maxQty = Math.max(1, Math.min(20, p.stock));
  const stockText = out ? "Out of stock"
    : p.stock <= 5 ? `Only ${p.stock} left in stock`
    : "In stock, ready to ship";

  return `
    <nav class="crumbs"><a href="#/shop">Shop</a> / <a href="#/shop?${qs({ category: p.category })}">${esc(p.category)}</a> / ${esc(p.name)}</nav>
    <div class="pdp">
      <div class="pdp-img ${tone(p.category)}">${photo(p, 900, 900)}</div>
      <div class="stack">
        <small class="cat">${esc(p.category)}</small>
        <h1 id="title" tabindex="-1">${esc(p.name)}</h1>
        <span class="stars">${stars(p.rating)}</span>
        <p class="price" style="font-size:1.8rem">${usd(p.priceCents)}</p>
        <p class="${out ? "bad" : p.stock <= 5 ? "warn" : "ok"}">${stockText}</p>
        <p class="muted">${esc(p.description)}</p>
        <div class="row buy">
          <div class="qty" role="group" aria-label="Quantity">
            <button type="button" data-step="-1" aria-label="Decrease quantity">−</button>
            <input id="pqty" value="1" data-max="${maxQty}" readonly aria-label="Quantity">
            <button type="button" data-step="1" aria-label="Increase quantity">+</button>
          </div>
          <button class="btn accent lg" data-add-detail="${p.id}" ${out ? "disabled" : ""}>${out ? "Sold out" : "Add to cart"}</button>
        </div>
        <ul class="perks">
          <li>Free standard shipping over $50</li>
          <li>30-day returns</li>
          <li>Secure checkout</li>
        </ul>
      </div>
    </div>`;
}

async function addToCart(id, qty) {
  if (!state.user) {
    state.redirect = location.hash || "#/shop";
    toast("Sign in to start your cart.", "info");
    return go("#/login");
  }
  const c = await api(`/cart/items/${id}?qty=${qty}`, { method: "POST" });
  setCartCount(c.count);
  toast("Added to your cart.", "success");
}

/* ---------- Cart ---------- */
async function viewCart() {
  const c = await api("/cart");
  setCartCount(c.count);
  if (!c.items.length) {
    return emptyBox("🛒", "Your cart is empty", "Items you add will wait for you here.", "#/shop", "Start shopping");
  }

  const lines = c.items.map((l) => `
    <li class="cline">
      <a class="cthumb ${tone(l.name)}" href="#/product/${l.productId}" tabindex="-1" aria-hidden="true">${photo({ id: l.productId, name: l.name, emoji: l.emoji }, 200, 200)}</a>
      <div class="grow">
        <a class="cname" href="#/product/${l.productId}">${esc(l.name)}</a>
        <p class="muted small">${usd(l.unitCents)} each</p>
        <div class="row gap">
          <div class="qty sm" role="group" aria-label="Quantity for ${esc(l.name)}">
            <button type="button" data-cart="${l.productId}" data-delta="-1" aria-label="Decrease">−</button>
            <span aria-live="polite">${l.qty}</span>
            <button type="button" data-cart="${l.productId}" data-delta="1" aria-label="Increase"
              ${l.qty >= Math.min(l.stock, 20) ? "disabled" : ""}>+</button>
          </div>
          <button class="link" data-remove="${l.productId}">Remove</button>
        </div>
        ${l.qty > l.stock ? `<small class="bad">Only ${l.stock} left</small>` : ""}
      </div>
      <strong class="cline-total">${usd(l.lineCents)}</strong>
    </li>`).join("");

  return `
    <h1 id="title" tabindex="-1">Your cart <small class="muted">(${c.count})</small></h1>
    <div class="two">
      <section class="card"><ul class="clist">${lines}</ul></section>
      <aside class="card sticky">
        <h2>Order summary</h2>
        ${totals(c, true)}
        <a class="btn accent block lg" href="#/checkout">Checkout</a>
      </aside>
    </div>`;
}

async function setQty(id, qty) {
  const c = await api(`/cart/items/${id}`, { method: "PUT", body: { qty } });
  setCartCount(c.count);
  if (qty === 0) toast("Removed from your cart.", "info");
  await render();
}

/* ---------- Checkout ---------- */
async function viewCheckout(r) {
  const method = r.params.get("shipping") === "express" ? "express" : "standard";
  const c = await api("/cart?shipping=" + method);
  setCartCount(c.count);
  if (!c.items.length) {
    return emptyBox("🛒", "Your cart is empty", "Add something first.", "#/shop", "Start shopping");
  }

  const stdPrice = c.subtotalCents >= 5000 ? "Free" : usd(599);
  return `
    <h1 id="title" tabindex="-1">Checkout</h1>
    <div class="two">
      <form id="checkout" class="card stack" novalidate>
        <h2>Shipping address</h2>
        <div class="grid2">
          <label class="field span">Full name
            <input name="fullName" value="${esc(state.user.name)}" autocomplete="name">
            <small class="err" data-err="fullName"></small>
          </label>
          <label class="field span">Street address
            <input name="address" autocomplete="street-address">
            <small class="err" data-err="address"></small>
          </label>
          <label class="field">City
            <input name="city" autocomplete="address-level2">
            <small class="err" data-err="city"></small>
          </label>
          <label class="field">Postal code
            <input name="postalCode" autocomplete="postal-code">
            <small class="err" data-err="postalCode"></small>
          </label>
        </div>

        <h2>Delivery</h2>
        <div class="ship">
          <label class="opt">
            <input type="radio" name="shipping" value="standard" ${method === "standard" ? "checked" : ""}>
            <span><b>Standard</b><small class="muted">3 to 5 business days</small></span>
            <b>${stdPrice}</b>
          </label>
          <label class="opt">
            <input type="radio" name="shipping" value="express" ${method === "express" ? "checked" : ""}>
            <span><b>Express</b><small class="muted">1 to 2 business days</small></span>
            <b>${usd(1499)}</b>
          </label>
        </div>

        <p id="form-err" class="err" role="alert"></p>
        <button id="place" class="btn accent lg block" type="submit">Place order · ${usd(c.totalCents)}</button>
        <p class="fine">Demo store: payment is simulated and no card is charged.</p>
      </form>

      <aside class="card sticky">
        <h2>Summary</h2>
        <ul class="mini">
          ${c.items.map((l) => `<li><span>${esc(l.name)} × ${l.qty}</span><span>${usd(l.lineCents)}</span></li>`).join("")}
        </ul>
        <div id="totals">${totals(c, true)}</div>
      </aside>
    </div>`;
}

async function refreshTotals(method) {
  const c = await api("/cart?shipping=" + encodeURIComponent(method));
  $("#totals").innerHTML = totals(c, true);
  $("#place").textContent = "Place order · " + usd(c.totalCents);
  history.replaceState(null, "", "#/checkout?shipping=" + method);
}

async function submitCheckout(form) {
  const fd = new FormData(form);
  const body = {
    fullName: String(fd.get("fullName") || "").trim(),
    address: String(fd.get("address") || "").trim(),
    city: String(fd.get("city") || "").trim(),
    postalCode: String(fd.get("postalCode") || "").trim(),
    shipping: String(fd.get("shipping") || "standard"),
  };
  setErrs(form, {});
  $("#form-err").textContent = "";
  const btn = $("#place");
  setBusy(btn, true, "Placing order…");
  state.checkoutKey = state.checkoutKey || crypto.randomUUID();
  try {
    const order = await api("/orders", {
      method: "POST", body, headers: { "Idempotency-Key": state.checkoutKey },
    });
    state.checkoutKey = null;
    setCartCount(0);
    go("#/order/" + encodeURIComponent(order.id) + "?placed=1");
  } catch (err) {
    if (err.status) state.checkoutKey = null;
    setErrs(form, err.fields || {});
    $("#form-err").textContent = err.message;
    setBusy(btn, false);
  }
}

/* ---------- Orders ---------- */
async function viewOrders() {
  const list = await api("/orders");
  if (!list.length) {
    return emptyBox("📦", "No orders yet", "Orders you place will appear here.", "#/shop", "Start shopping");
  }
  return `
    <h1 id="title" tabindex="-1">Your orders</h1>
    <section class="card list">
      ${list.map((o) => `
        <a class="orow" href="#/order/${esc(o.id)}">
          <div class="grow">
            <strong>${esc(o.id)}</strong>
            <p class="muted small">Placed ${fmtDate(o.placedAt)} · ${o.items.reduce((n, l) => n + l.qty, 0)} items</p>
          </div>
          ${pill(o.status)}
          <strong>${usd(o.totalCents)}</strong>
        </a>`).join("")}
    </section>`;
}

async function viewOrder(r) {
  const o = await api("/orders/" + encodeURIComponent(r.id));
  const cur = STEPS.indexOf(o.status);
  const track = o.status === "CANCELLED"
    ? `<p class="bad">This order was cancelled and its items went back to stock.</p>`
    : `<ol class="track">${STEPS.map((s, i) =>
        `<li class="${i <= cur ? "on" : ""}"><span class="dot" aria-hidden="true"></span>${label(s)}</li>`).join("")}</ol>`;

  const items = o.items.map((l) => `
    <li class="oline">
      <span class="othumb ${tone(l.name)}">${photo({ id: l.productId, name: l.name, emoji: l.emoji }, 160, 160)}</span>
      <span class="grow">${esc(l.name)} <small class="muted">× ${l.qty}</small></span>
      <strong>${usd(l.unitCents * l.qty)}</strong>
    </li>`).join("");

  const events = o.timeline.slice().reverse().map((e) => `
    <li><strong>${label(e.status)}</strong> <span class="muted">${esc(e.note)}</span>
      <br><small class="muted">${fmtTime(e.at)}</small></li>`).join("");

  return `
    ${r.params.get("placed") ? `<div class="banner" role="status">✓ Thank you! Order ${esc(o.id)} is confirmed.</div>` : ""}
    <nav class="crumbs"><a href="#/orders">Your orders</a> / ${esc(o.id)}</nav>
    <h1 id="title" tabindex="-1">Order ${esc(o.id)} ${pill(o.status)}</h1>
    <div class="two">
      <div class="stack">
        <section class="card"><h2>Tracking</h2>${track}</section>
        <section class="card"><h2>Items</h2><ul class="olist">${items}</ul></section>
        <section class="card"><h2>Activity</h2><ul class="events">${events}</ul></section>
      </div>
      <aside class="stack">
        <section class="card">
          <h2>Shipping to</h2>
          <p>${esc(o.customerName)}<br>${esc(o.address)}</p>
          <small class="muted">${o.shipping === "express" ? "Express" : "Standard"} shipping</small>
        </section>
        <section class="card">
          <h2>Payment</h2>
          ${totals({
            subtotalCents: o.subtotalCents, shippingCents: o.shippingCents,
            taxCents: o.taxCents, totalCents: o.totalCents,
          })}
          ${o.status === "PLACED" ? `<button class="btn ghost block" data-cancel="${esc(o.id)}">Cancel order</button>` : ""}
        </section>
      </aside>
    </div>`;
}

async function cancelOrder(id) {
  if (!confirm("Cancel this order? Items go back to stock.")) return;
  await api(`/orders/${encodeURIComponent(id)}/cancel`, { method: "POST" });
  toast("Order cancelled.", "success");
  await render();
}

/* ---------- Sign in and create account ---------- */
function viewLogin() {
  return `
    <section class="card auth stack">
      <h1 id="title" tabindex="-1">Sign in</h1>
      <p class="muted">Sign in for faster checkout and order tracking.</p>
      <form id="login" class="stack" novalidate>
        <label class="field">Username
          <input name="username" autocomplete="username" autocapitalize="none">
        </label>
        <label class="field">Password
          <input name="password" type="password" autocomplete="current-password">
        </label>
        <p id="login-err" class="err" role="alert"></p>
        <button class="btn accent block" type="submit">Sign in</button>
      </form>
      <div class="demo">
        <button class="link" data-demo="demo">Use shopper demo</button>

      </div>
      <p class="fine">New here? <a href="#/register">Create an account</a></p>
    </section>`;
}

function viewRegister() {
  return `
    <section class="card auth stack">
      <h1 id="title" tabindex="-1">Create your account</h1>
      <p class="muted">Save your details for faster checkout and track every order.</p>
      <form id="register" class="stack" novalidate>
        <label class="field">Full name
          <input name="name" autocomplete="name">
          <small class="err" data-err="name"></small>
        </label>
        <label class="field">Username
          <input name="username" autocomplete="username" autocapitalize="none">
          <small class="muted small">3 to 20 letters, numbers, or underscores.</small>
          <small class="err" data-err="username"></small>
        </label>
        <label class="field">Password
          <input name="password" type="password" autocomplete="new-password">
          <small class="err" data-err="password"></small>
        </label>
        <label class="field">Confirm password
          <input name="confirm" type="password" autocomplete="new-password">
          <small class="err" data-err="confirm"></small>
        </label>
        <p id="reg-err" class="err" role="alert"></p>
        <button class="btn accent block" type="submit">Create account</button>
      </form>
      <p class="fine">Already have an account? <a href="#/login">Sign in</a></p>
    </section>`;
}

async function submitLogin(form) {
  const username = form.elements.username.value.trim().toLowerCase();
  const password = form.elements.password.value;
  const errEl = $("#login-err");
  errEl.textContent = "";
  if (!username || !password) {
    errEl.textContent = "Enter your username and password.";
    return;
  }
  const btn = form.querySelector("button[type=submit]");
  setBusy(btn, true, "Signing in…");
  try {
    await startSession(await api("/auth/login", { method: "POST", body: { username, password }, auth: false }));
  } catch (err) {
    errEl.textContent = err.message;
    setBusy(btn, false);
  }
}

async function submitRegister(form) {
  const fd = new FormData(form);
  const name = String(fd.get("name") || "").trim();
  const username = String(fd.get("username") || "").trim().toLowerCase();
  const password = String(fd.get("password") || "");
  const confirm = String(fd.get("confirm") || "");

  const errs = {};
  if (name.length < 2) errs.name = "Enter your full name.";
  if (!/^[a-z0-9_]{3,20}$/.test(username)) errs.username = "Use 3 to 20 letters, numbers, or underscores.";
  if (password.length < 8) errs.password = "Use at least 8 characters.";
  if (confirm !== password) errs.confirm = "Passwords don't match.";
  setErrs(form, errs);
  if (Object.keys(errs).length) return;

  const btn = form.querySelector("button[type=submit]");
  setBusy(btn, true, "Creating account…");
  try {
    await startSession(await api("/auth/register", { method: "POST", body: { name, username, password }, auth: false }));
  } catch (err) {
    setErrs(form, err.fields || {});
    if (!Object.keys(err.fields || {}).length) $("#reg-err").textContent = err.message;
    setBusy(btn, false);
  }
}

function demo(who) {
  const f = $("#login");
  if (!f) return;
  f.elements.username.value = who;
  f.elements.password.value = who + "123";
  f.requestSubmit();
}

/* ---------- Admin ---------- */
async function viewAdmin(r) {
  const tab = r.params.get("tab") || "overview";
  const status = r.params.get("status") || "";
  const [stats, orders, products] = await Promise.all([
    api("/admin/stats"),
    api("/admin/orders" + (status ? "?" + qs({ status }) : "")),
    api("/products", { auth: false }),
  ]);
  state.products = products;

  const tabs = [["overview", "Overview"], ["orders", "Orders"], ["products", "Products"]]
    .map(([k, t]) => `<a class="${tab === k ? "on" : ""}" href="#/admin?tab=${k}">${t}</a>`).join("");

  let body;
  if (tab === "orders") {
    const options = ["", "PLACED", "PACKED", "SHIPPED", "DELIVERED", "CANCELLED"]
      .map((s) => `<option value="${s}"${s === status ? " selected" : ""}>${s ? label(s) : "All statuses"}</option>`).join("");
    body = `
      <div class="row head"><label class="field" style="grid-auto-flow:column;align-items:center">Status
        <select id="status-filter" style="width:auto;min-width:180px">${options}</select></label></div>
      <section class="card">${ordersTable(orders)}</section>`;
  } else if (tab === "products") {
    body = `
      <div class="row head"><p class="muted">Edit price or stock, then save the row.</p>
        <button class="btn accent" data-new-product>Add product</button></div>
      <section class="card">${productsTable(products)}</section>`;
  } else {
    body = `
      <div class="stats">
        ${[["Revenue", usd(stats.revenueCents)], ["Orders", stats.orderCount],
           ["Open orders", stats.openOrders], ["Low stock items", stats.lowStock]]
          .map(([k, v]) => `<div class="card stat"><span class="muted">${k}</span><strong>${v}</strong></div>`).join("")}
      </div>
      <section class="card"><h2>Recent orders</h2>${ordersTable(orders.slice(0, 5))}</section>`;
  }

  return `
    <div class="row admin-head">
      <h1 id="title" tabindex="-1">Store dashboard</h1>
      <nav class="tabs" aria-label="Admin sections">${tabs}</nav>
    </div>
    ${body}`;
}

function ordersTable(list) {
  if (!list.length) return `<p class="muted">No orders to show.</p>`;
  const rows = list.map((o) => {
    const next = NEXT[o.status] || [];
    const action = next.length
      ? `<div class="row gap admin-row">
           <select data-next="${esc(o.id)}" aria-label="Next status for ${esc(o.id)}">
             ${next.map((s) => `<option value="${s}">${label(s)}</option>`).join("")}
           </select>
           <button class="btn sm ghost" data-update="${esc(o.id)}">Update</button>
         </div>`
      : `<span class="muted">Closed</span>`;
    return `
      <tr>
        <td><strong>${esc(o.id)}</strong><div class="muted small">${esc(o.customerName)}</div></td>
        <td>${fmtDate(o.placedAt)}</td>
        <td>${o.items.reduce((n, l) => n + l.qty, 0)}</td>
        <td>${usd(o.totalCents)}</td>
        <td>${pill(o.status)}</td>
        <td>${action}</td>
      </tr>`;
  }).join("");
  return `
    <div class="scroll">
      <table>
        <thead><tr><th>Order</th><th>Date</th><th>Items</th><th>Total</th><th>Status</th><th><span class="sr">Action</span></th></tr></thead>
        <tbody>${rows}</tbody>
      </table>
    </div>`;
}

function productsTable(list) {
  const rows = list.map((p) => `
    <tr>
      <td>
        <div class="prod">
          <span class="thumb ${tone(p.category)}">${photo(p, 120, 120)}</span>
          <span><strong>${esc(p.name)}</strong><br><small class="muted">${esc(p.category)}</small></span>
        </div>
      </td>
      <td><input class="num" data-f="price" type="number" step="0.01" min="0.01"
           value="${(p.priceCents / 100).toFixed(2)}" aria-label="Price for ${esc(p.name)}"></td>
      <td><input class="num" data-f="stock" type="number" step="1" min="0"
           value="${p.stock}" aria-label="Stock for ${esc(p.name)}"></td>
      <td><button class="btn sm ghost" data-save="${p.id}">Save</button></td>
    </tr>`).join("");
  return `
    <div class="scroll">
      <table>
        <thead><tr><th>Product</th><th>Price</th><th>Stock</th><th><span class="sr">Save</span></th></tr></thead>
        <tbody>${rows}</tbody>
      </table>
    </div>`;
}

function openProductForm() {
  const cats = state.categories.map((c) => `<option value="${esc(c)}"></option>`).join("");
  openDialog(`
    <h2>Add product</h2>
    <form id="pform" class="grid2" novalidate>
      <label class="field span">Name
        <input name="name"><small class="err" data-err="name"></small>
      </label>
      <label class="field">Category
        <input name="category" list="cat-list"><datalist id="cat-list">${cats}</datalist>
        <small class="err" data-err="category"></small>
      </label>
      <label class="field">Icon (emoji)
        <input name="emoji" value="📦" maxlength="8"><small class="err" data-err="emoji"></small>
      </label>
      <label class="field">Price (USD)
        <input name="price" inputmode="decimal"><small class="err" data-err="priceCents"></small>
      </label>
      <label class="field">Stock
        <input name="stock" inputmode="numeric"><small class="err" data-err="stock"></small>
      </label>
      <label class="field">Badge
        <select name="badge"><option value="">None</option><option>New</option><option>Sale</option><option>Bestseller</option></select>
      </label>
      <label class="field span">Description
        <textarea name="description" rows="3"></textarea>
      </label>
      <div class="span row end">
        <button class="btn ghost" type="button" data-close>Cancel</button>
        <button class="btn accent" type="submit">Save product</button>
      </div>
    </form>`);
}

async function submitProduct(form) {
  const fd = new FormData(form);
  const price = String(fd.get("price") || "").trim();
  const stock = String(fd.get("stock") || "").trim();
  const body = {
    name: String(fd.get("name") || "").trim(),
    category: String(fd.get("category") || "").trim(),
    emoji: String(fd.get("emoji") || "").trim() || "📦",
    description: String(fd.get("description") || "").trim(),
    priceCents: price === "" ? null : Math.round(Number(price) * 100),
    stock: stock === "" ? null : Number(stock),
    badge: String(fd.get("badge") || "") || null,
  };
  setErrs(form, {});
  try {
    await api("/admin/products", { method: "POST", body });
    closeDialog();
    toast("Product added to the catalog.", "success");
    await render();
  } catch (err) {
    setErrs(form, err.fields || {});
    if (!Object.keys(err.fields || {}).length) toast(err.message, "error");
  }
}

async function saveProduct(id, row) {
  const p = state.products.find((x) => String(x.id) === String(id));
  const price = Number(row.querySelector('[data-f="price"]').value);
  const stock = Number(row.querySelector('[data-f="stock"]').value);
  await api("/admin/products/" + id, {
    method: "PUT",
    body: {
      name: p.name, category: p.category, emoji: p.emoji, description: p.description || "",
      priceCents: Math.round(price * 100), stock, badge: p.badge || null,
    },
  });
  toast("Saved " + p.name + ".", "success");
  await render();
}

async function updateOrder(id) {
  const status = document.querySelector(`[data-next="${id}"]`).value;
  await api(`/admin/orders/${encodeURIComponent(id)}/status`, { method: "POST", body: { status } });
  toast(`Order ${id} updated.`, "success");
  await render();
}

/* ---------- Events ---------- */
document.addEventListener("submit", (e) => {
  e.preventDefault();
  const f = e.target;
  const run = (fn) => fn().catch((err) => toast(err.message, "error"));
  if (f.id === "search") go("#/shop?" + qs({ q: f.elements.q.value.trim() }));
  else if (f.id === "login") run(() => submitLogin(f));
  else if (f.id === "register") run(() => submitRegister(f));
  else if (f.id === "checkout") run(() => submitCheckout(f));
  else if (f.id === "pform") run(() => submitProduct(f));
});

document.addEventListener("change", (e) => {
  const t = e.target;
  const r = route();
  if (t.id === "sort") {
    go("#/shop?" + qs({ q: r.params.get("q") || "", category: r.params.get("category") || "", sort: t.value }));
  } else if (t.id === "status-filter") {
    go("#/admin?" + qs({ tab: "orders", status: t.value }));
  } else if (t.name === "shipping" && t.form && t.form.id === "checkout") {
    refreshTotals(t.value).catch((err) => toast(err.message, "error"));
  }
});

document.addEventListener("input", (e) => {
  const t = e.target;
  if (!t.form || !t.name) return;
  const msg = t.form.querySelector(`[data-err="${t.name}"]`);
  if (msg) msg.textContent = "";
});

document.addEventListener("click", (e) => {
  const el = e.target.closest("button");
  if (!el) return;
  const act = (fn) => fn().catch((err) => toast(err.message, "error"));

  if (el.id === "n-out") return act(() => signOut(false));
  if (el.id === "theme") return toggleTheme();
  if (el.hasAttribute("data-close")) return closeDialog();
  if (el.hasAttribute("data-retry")) return render();
  if (el.hasAttribute("data-new-product")) return openProductForm();
  if (el.dataset.add) return act(() => addToCart(el.dataset.add, 1));
  if (el.dataset.addDetail) return act(() => addToCart(el.dataset.addDetail, Number($("#pqty").value) || 1));
  if (el.dataset.step) {
    const input = $("#pqty");
    const max = Number(input.dataset.max);
    input.value = String(Math.min(max, Math.max(1, Number(input.value) + Number(el.dataset.step))));
    return;
  }
  if (el.dataset.cart) {
    const current = Number(el.parentElement.querySelector("span").textContent);
    return act(() => setQty(el.dataset.cart, current + Number(el.dataset.delta)));
  }
  if (el.dataset.remove) return act(() => setQty(el.dataset.remove, 0));
  if (el.dataset.cancel) return act(() => cancelOrder(el.dataset.cancel));
  if (el.dataset.update) return act(() => updateOrder(el.dataset.update));
  if (el.dataset.save) return act(() => saveProduct(el.dataset.save, el.closest("tr")));
  if (el.dataset.demo) return demo(el.dataset.demo);
});

$("#modal").addEventListener("click", (e) => {
  if (e.target.id === "modal") closeDialog();
});

document.addEventListener("keydown", (e) => {
  if (e.key === "Escape" && !$("#modal").hidden) closeDialog();
});

/* ---------- Start ---------- */
(async function init() {
  if (state.token) {
    try {
      state.user = await api("/me");
    } catch {
      state.user = null;
      state.token = null;
      localStorage.removeItem("ns.token");
    }
  }
  try {
    const all = await api("/products", { auth: false });
    state.categories = [...new Set(all.map((p) => p.category))].sort();
  } catch (err) {
    toast(err.message, "error");
  }
  await refreshCartCount();
  window.addEventListener("hashchange", render);
  if (!location.hash) location.hash = "#/shop";
  else render();
})();
</script>
</body>
</html>
""";
}
