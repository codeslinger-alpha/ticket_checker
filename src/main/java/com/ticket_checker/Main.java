package com.ticket_checker;

import java.io.File;
import java.io.FileNotFoundException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Scanner;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import com.driftt.email.EmailMessage;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.TimeoutError;
import com.microsoft.playwright.options.Cookie;
import com.microsoft.playwright.options.WaitForSelectorState;
import com.microsoft.playwright.options.WaitUntilState;
import com.ticket_checker.MailService.Mail;

import jakarta.mail.MessagingException;

import static com.microsoft.playwright.options.AriaRole.BUTTON;
import static java.lang.Integer.parseInt;
import static java.lang.Math.max;

class TicketException extends Exception {
    TicketException(String errmsg) {
        super(errmsg);
    }
}

class CriticalTicketException extends Exception {
    CriticalTicketException(String errmsg) {
        super(errmsg);
    }
}

public class Main {

    // ---------------- constants ----------------

    // Always English: the site's button/time text is English, whatever the JVM
    // locale is
    static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyy-M-d", Locale.ENGLISH);
    static final DateTimeFormatter DAY_BUTTON_FMT = DateTimeFormatter.ofPattern("dd MMM", Locale.ENGLISH);
    static final DateTimeFormatter TIME_FMT = new DateTimeFormatterBuilder()
            .parseCaseInsensitive()
            .appendPattern("h:mm a")
            .toFormatter(Locale.ENGLISH);

    static final String SHOWTIMES_URL = "https://starcineplex.com/showtimes";
    static final String LOGIN_PREFIX = "https://starcineplex.com/login";
    static final String PAYMENT_PREFIX = "https://pay.sslcommerz.com/";

    // One round trip for every seat: [state, id, aria-label]
    static final String SEAT_SCAN_JS = "els => els.map(e => ["
            + "e.getAttribute('data-seat-state'), "
            + "e.getAttribute('data-seat-id'), "
            + "e.getAttribute('aria-label')])";

    // ---------------- configuration ----------------

    static LocalDate start_date = parseOptionalDate(Config.get("START_DATE")); // null = start today
    static LocalDate end_date = LocalDate.parse(Config.require("END_DATE").trim(), DATE_FMT);

    static LocalTime start_time = LocalTime.parse(Config.get("START_TIME", "00:00")),
            end_time = LocalTime.parse(Config.get("END_TIME", "23:59"));
    static String branch = Config.require("BRANCH");
    static String movie = Config.require("MOVIE");
    static String format = Config.get("FORMAT", "[data-format='2D'],[data-format='3D']");

    static int topOffset = parseInt(Config.get("TOP_OFFSET", "4")),
            bottomOffset = parseInt(Config.get("BOTTOM_OFFSET", "4")),
            leftOffset = parseInt(Config.get("LEFT_OFFSET", "5")),
            rightOffset = parseInt(Config.get("RIGHT_OFFSET", "5"));
    static int minPrice = parseInt(Config.get("MIN_PRICE", "0")),
            maxPrice = parseInt(Config.get("MAX_PRICE", "" + Integer.MAX_VALUE));
    static int targetSeats = parseInt(Config.require("TARGET_SEATS"));

    static String phone = Config.require("PHONE");

    static int defaultTimeout = parseInt(Config.get("PLAYWRIGHT_DEFAULT_TIMEOUT", "5000"));
    static int navigationTimeout = parseInt(Config.get("PLAYWRIGHT_NAVIGATION_TIMEOUT", "30000"));
    static int pageChangeTimeout = parseInt(Config.get("PAGE_CHANGE_TIMEOUT", "10000"));
    static int replyMinutes = parseInt(Config.get("REPLY_TIMEOUT", "10"));
    static int pollSeconds = parseInt(Config.get("POLL_SECONDS", "0"));

    static String[] mailRecipients = Config.require("RECIPIENTS").trim().split("[\\s,;]+");
    static String botAddress = Config.require("TICKET_CHECKER_EMAIL").trim().toLowerCase();
    static List<Cookie> cookies = new ArrayList<>();

    static boolean debug = Config.get("DEBUG", "false").equalsIgnoreCase("true");
    static MailService mail = new MailService(
            Config.require("TICKET_CHECKER_EMAIL"),
            Config.require("TICKET_CHECKER_APP_PASSWORD"));

    // ---------------- small helpers ----------------

    static LocalDate parseOptionalDate(String s) {
        return (s == null || s.isBlank()) ? null : LocalDate.parse(s.trim(), DATE_FMT);
    }

    // "Alice Smith <alice@example.com>" -> "alice@example.com"
    static String addressOf(String sender) {
        int lt = sender.lastIndexOf('<');
        int gt = sender.lastIndexOf('>');
        String address = (lt >= 0 && gt > lt) ? sender.substring(lt + 1, gt) : sender;
        return address.trim().toLowerCase();
    }

    // True for a new mail from one of the recipients (never from the bot itself)
    static boolean isReplyFromRecipient(Mail m) {
        String from = addressOf(m.sender);

        if (from.isEmpty() || from.equals(botAddress))
            return false;

        for (String r : mailRecipients)
            if (r.trim().equalsIgnoreCase(from))
                return true;

        return false;
    }

    // First line of an exception message (Playwright messages carry a long call
    // log)
    static String brief(Throwable e) {
        String m = String.valueOf(e.getMessage());
        return m.lines().findFirst().orElse(m);
    }

    static boolean clickButton(Page page, String text) {
        try {
            page.getByRole(BUTTON,
                    new Page.GetByRoleOptions().setName(text)).click(new Locator.ClickOptions().setForce(true));
            return true;
        } catch (TimeoutError e) {
            System.out.println("Error clicking " + text + "\n." + e);
            return false;
        }
    }

    static LocalTime toLocalTime(String time) {
        // The site may use a non-breaking space before AM/PM
        return LocalTime.parse(time.replace('\u00A0', ' ').replace('\u202F', ' ').trim(), TIME_FMT);
    }

    static int suffixToInt(String str) {
        StringBuilder sb = new StringBuilder();
        for (int k = str.length() - 1; k >= 0 && '0' <= str.charAt(k) && str.charAt(k) <= '9'; k--) {
            sb.append(str.charAt(k));
        }
        return Integer.parseInt(sb.reverse().toString());
    }

    static record Pair(int i, int j) {
    }

    static List<Pair> solveGrid(boolean[][] grid) {
        boolean rev = false;
        int n = grid.length, m = grid[0].length;
        if (n > m) {
            rev = true;
            boolean[][] t = new boolean[m][n];
            for (int i = 0; i < n; i++)
                for (int j = 0; j < m; j++)
                    t[j][i] = grid[i][j];
            grid = t;
            n = n ^ m;
            m = n ^ m;
            n = n ^ m;
        }
        int[] best = { Integer.MAX_VALUE, Integer.MAX_VALUE, -1, -1 };// area,height,i.lj
        for (int r1 = 0; r1 < n; r1++) {
            int[] col = new int[m];
            for (int r2 = r1; r2 < n; r2++) {
                for (int j = 0; j < m; j++)
                    col[j] += grid[r2][j] ? 1 : 0;
                int l = 0, sum = 0;
                for (int r = 0; r < m; r++) {
                    sum += col[r];
                    while (sum - col[l] >= targetSeats) {
                        sum -= col[l++];
                    }
                    if (sum >= targetSeats) {
                        int area = (r - l + 1) * (r2 - r1 + 1), height = r2 - r1 + 1;
                        if (area < best[0] || (area == best[0] && height < best[1]))
                            best = new int[] { area, height, r1, l };
                    }
                }

            }
        }
        List<Pair> seats = new ArrayList<>();
        if (best[2] == -1)
            return seats;
        int rj = best[3] + best[0] / best[1] - 1, r2 = best[2] + best[1] - 1;
        for (int i = best[2]; i <= r2; i++)
            for (int j = best[3]; j <= rj; j++) {
                if (seats.size() == targetSeats)
                    break;
                if (grid[i][j]) {
                    if (rev)
                        seats.add(new Pair(j, i));
                    else
                        seats.add(new Pair(i, j));
                }
            }
        return seats;
    }

    // ---------------- page helpers ----------------

    // The showtimes of the wanted movie on one date, plus the date's button label
    record Day(Locator showtimes, String label) {
    }

    // Reload the showtimes page, pick date + branch, and find the movie's
    // showtimes.
    // Throws TimeoutError (with a readable message) if any of that fails.
    static boolean debugDumped = false;

    static void dumpDebug(Page page, String why) {
        if (debugDumped)
            return; // once is enough, don't fill the disk
        debugDumped = true;
        try {
            String stamp = String.valueOf(System.currentTimeMillis());
            System.err.println("DEBUG [" + why + "] url=" + page.url() + " title=" + page.title());
            System.err.println("Buttons on page: " + page.getByRole(BUTTON).allInnerTexts());
            page.screenshot(new Page.ScreenshotOptions()
                    .setPath(java.nio.file.Path.of("debug-" + stamp + ".png")).setFullPage(true));
            java.nio.file.Files.writeString(java.nio.file.Path.of("debug-" + stamp + ".html"), page.content());
        } catch (Exception e) {
            System.err.println("debug dump failed: " + brief(e));
        }
    }

    static Day openDay(Page page, LocalDate day) {
        var resp = page.navigate(SHOWTIMES_URL);
        int status = resp == null ? 0 : resp.status();
        System.err.println("HTTP " + status + " " + page.url());
        if (status == 403 || status == 429)
            throw new IllegalStateException("Site answered HTTP " + status
                    + " (bot protection or rate limit). Stopping instead of retrying.");

        String label = day.format(DAY_BUTTON_FMT);

        if (!clickButton(page, label) || !clickButton(page, branch)) {
            if (debug)
                dumpDebug(page, "date/branch click");
            throw new TimeoutError("Couldn't select date '" + label + "' or branch '" + branch + "'");
        }
        // last() = innermost matching <li>
        var movieBar = page.locator("li").filter(new Locator.FilterOptions().setHasText(movie)).last();
        var showtimes = movieBar.locator("a.stub:has(span:has(" + format + "))");

        // Wait until the list has rendered at all, then look for our movie WITHOUT
        // waiting:
        // a date where the movie isn't playing is skipped immediately instead of after
        // a timeout.
        try {
            page.locator("a.stub").first().waitFor(new Locator.WaitForOptions().setTimeout(defaultTimeout));
        } catch (TimeoutError e) {
            throw new TimeoutError("No showtimes listed for " + label);
        }

        if (showtimes.count() == 0)
            throw new TimeoutError("No showtimes of '" + movie + "' on " + label);

        return new Day(showtimes, label);
    }

    // true = back on the showtimes list, false = couldn't get back
    static boolean tryReset(Supplier<Day> reset) {
        try {
            reset.get();
            return true;
        } catch (TimeoutError e) {
            System.err.println("Couldn't go back to the showtimes list: " + brief(e));
            return false;
        }
    }

    // Wait until the URL differs from prevURL (returns as soon as navigation
    // commits)
    static void waitForPageChange(Page page, String prevURL) throws TimeoutError {
        page.waitForURL(u -> !u.equals(prevURL),
                new Page.WaitForURLOptions()
                        .setWaitUntil(WaitUntilState.COMMIT)
                        .setTimeout(pageChangeTimeout));
    }

    static Locator seatLocator(Page page, String seatId) {
        return page.locator("button[data-seat-id='" + seatId + "']");
    }

    // Event-driven wait for a seat to reach a state (no sleeping, no stale reads)
    static boolean waitSeatState(Page page, String seatId, String state, double timeoutMs) {
        try {
            page.locator("button[data-seat-id='" + seatId + "'][data-seat-state='" + state + "']")
                    .waitFor(new Locator.WaitForOptions()
                            .setState(WaitForSelectorState.ATTACHED)
                            .setTimeout(timeoutMs));
            return true;
        } catch (TimeoutError e) {
            System.err.println("Error in waitSeatStateI(): " + e);
            return false;
        }
    }

    // ---------------- seat map ----------------

    // Hall size (from ALL seats, sold ones included) + the usable available seat
    // ids
    record SeatScan(int rows, int cols, List<Pair> available) {
    }

    @SuppressWarnings("unchecked")
    static SeatScan scanSeats(Page page, Locator allSeats, HashMap<Pair, String> seatId) {
        List<List<Object>> raw = (List<List<Object>>) allSeats.evaluateAll(SEAT_SCAN_JS);
        return parseSeats(page, raw, seatId);
    }

    static SeatScan parseSeats(Page page, List<List<Object>> raw, HashMap<Pair, String> seatId) {
        int rows = 0, cols = 0;
        List<Pair> available = new ArrayList<>();// 1 based

        for (List<Object> s : raw) {
            String state = (String) s.get(0), id = (String) s.get(1), label = (String) s.get(2);

            if (id == null || id.isEmpty())
                continue;

            int idrow, idcol;
            try {
                idrow = id.charAt(0) - 'A' + 1;
                idcol = suffixToInt(id);
                seatId.put(new Pair(idrow, idcol), id);// 1 based index
            } catch (NumberFormatException e) {
                e.printStackTrace();
                continue;
            }
            if (idrow < 1 || idcol < 1)
                continue;

            // Hall size comes from every seat, whatever its state or price
            rows = max(rows, idrow);
            cols = max(cols, idcol);

            // Sold seats are skipped before parsing the price: their label may have none
            if (!"available".equals(state) && !"selected".equals(state))
                continue;
            if (idrow <= topOffset || idcol <= leftOffset || label == null)
                continue;

            int price;
            try {
                price = suffixToInt(label);
            } catch (NumberFormatException e) {
                e.printStackTrace();
                continue;
            }
            if (price < minPrice || price > maxPrice)
                continue;

            if ("selected".equals(state)) {
                seatLocator(page, id).click(); // leftover selection: release it first
                if (!waitSeatState(page, id, "available", 2000))
                    continue;
            }
            available.add(new Pair(idrow, idcol));
        }
        return new SeatScan(rows, cols, available);
    }

    static boolean[][] buildGrid(SeatScan scan) {
        boolean[][] grid = new boolean[scan.rows()][scan.cols()];
        for (Pair id : scan.available()) {
            int idrow = id.i(), idcol = id.j();
            if (idrow > scan.rows() - bottomOffset || idcol > scan.cols() - rightOffset)
                continue;
            grid[idrow - 1][idcol - 1] = true;
        }
        return grid;
    }

    // ---------------- main ----------------

    public static void main(String[] args) {

        try (Playwright pl = Playwright.create();
                Scanner cookie_file = new Scanner(new File(Config.require("COOKIE_PATH")), "UTF-8")) {

            if (targetSeats < 1)
                throw new CriticalTicketException("TARGET_SEATS must be at least 1");
            if (start_date != null && start_date.isAfter(end_date))
                throw new CriticalTicketException("START_DATE is after END_DATE");

            ZoneId zone = ZoneId.of(Config.get("ZONE_ID", "Asia/Dhaka"));

            mail.sendMail("Started ticket_checker", "Email service works!", mailRecipients);

            var browserConfig = new BrowserType.LaunchOptions();

            if (Config.get("HEADLESS", "true").equalsIgnoreCase("false"))
                browserConfig.setHeadless(false).setSlowMo(1000);
            var browser = pl.firefox().launch(
                    browserConfig);

            var context = browser.newContext(new Browser.NewContextOptions()
                    .setLocale("en-GB") // use whatever your PC browser shows ("07 Dec" = day-first)
                    .setTimezoneId(zone.getId())
                    .setViewportSize(1280, 720));
            context.setDefaultTimeout(defaultTimeout);
            context.setDefaultNavigationTimeout(navigationTimeout);

            while (cookie_file.hasNextLine()) {
                String raw = cookie_file.nextLine().trim();
                if (raw.isEmpty())
                    continue;
                var line = raw.split("\\s+");
                if (line.length != 6)
                    throw new RuntimeException("Invalid syntax in config file");
                cookies.add(new Cookie(line[0],
                        line[1])
                        .setDomain(line[2])
                        .setPath(line[3])
                        .setHttpOnly(Boolean.parseBoolean(line[4]))
                        .setSecure(Boolean.parseBoolean(line[5])));
            }

            context.addCookies(cookies);
            var page = context.newPage();
            if (debug)
                page.onResponse(r -> {
                    if (r.status() >= 400)
                        System.err.println("HTTP " + r.status() + " " + r.url());
                });
            while (true) {
                long sweepStart = System.nanoTime();

                LocalDate today = LocalDate.now(zone);
                if (today.isAfter(end_date))
                    throw new CriticalTicketException("End date " + end_date + " has passed");
                LocalDate from = (start_date != null && start_date.isAfter(today)) ? start_date : today;

                for (LocalDate cur = from; !cur.isAfter(end_date); cur = cur.plusDays(1)) {
                    final LocalDate day = cur;
                    Supplier<Day> reset = () -> openDay(page, day);

                    Day opened;
                    try {
                        opened = reset.get();
                    } catch (TimeoutError e) {
                        System.err.println("Skipping " + day + ": " + brief(e));
                        continue;
                    }
                    Locator showtimes = opened.showtimes();
                    String formattedDate = opened.label();

                    for (int i = 0; i < showtimes.count(); i++) {
                        try {

                            var showtime = showtimes.nth(i);
                            String time;
                            try {
                                time = showtime.locator("span[class='stub__time tabular']").innerText();
                            } catch (TimeoutError e) {
                                throw new TicketException("Error extracting showtime innerText");
                            }

                            LocalTime showTime;
                            try {
                                showTime = toLocalTime(time);
                            } catch (DateTimeParseException e) {
                                throw new TicketException("Can't parse showtime '" + time + "'");
                            }
                            if (showTime.isBefore(start_time) || showTime.isAfter(end_time))
                                continue;

                            try {
                                showtime.click();
                            } catch (TimeoutError e) {
                                throw new TicketException("Error clicking showtime " + time);
                            }

                            var allSeats = page.locator("button[data-seat-state]");
                            try {
                                allSeats.first().waitFor(new Locator.WaitForOptions().setTimeout(defaultTimeout));
                            } catch (TimeoutError e) {
                                throw new TicketException("No seats for " + formattedDate + " " + time);
                            }
                            HashMap<Pair, String> seatIdMap = new HashMap<>();
                            SeatScan scan = scanSeats(page, allSeats, seatIdMap);
                            if (scan.rows() == 0 || scan.cols() == 0)
                                throw new TicketException("Row or column size is zero");

                            var selectedSeats = solveGrid(buildGrid(scan));
                            System.err.println(selectedSeats);
                            if (selectedSeats.size() != targetSeats) {
                                throw new TicketException("Not enough seats found");
                            }

                            int cnt = 0;
                            for (Pair p : selectedSeats) {
                                String seatId = seatIdMap.get(new Pair(p.i() + 1, p.j() + 1))/*
                                                                                              * "" + (char) (p.i + 'A')
                                                                                              * + (1 + p.j) => This
                                                                                              * expression doesn't
                                                                                              * always work. Like E06
                                                                                              * instead of E6. Fix: use
                                                                                              * map
                                                                                              */;
                                try {
                                    var seatButton = seatLocator(page, seatId);
                                    if ("available".equals(seatButton.getAttribute("data-seat-state")))
                                        seatButton.click();

                                    if (waitSeatState(page, seatId, "selected", 2000))
                                        cnt++;
                                    else
                                        break;
                                } catch (TimeoutError e) {
                                    System.err.println("Error selecting seats");
                                    e.printStackTrace();
                                    break;
                                }
                            }
                            if (cnt != targetSeats) {
                                throw new TicketException("Couldn't select all seats");
                            }

                            byte[] ss = page.screenshot();

                            String before = page.url();
                            page.locator("button:has-text('Continue')").click();

                            try {
                                waitForPageChange(page, before);
                            } catch (TimeoutError e) {
                                throw new TicketException("Page didn't change after Continue");
                            }

                            if (page.url().startsWith(LOGIN_PREFIX)) {
                                throw new CriticalTicketException("Your cookies may be expired");
                            }
                            page.locator("input[id='tenant-terms-accept']").check();
                            page.locator("input[id='tenant-checkout-phone']").fill(phone);

                            page.locator("button[aria-label^='Pay']").click();

                            // Wait for the gateway itself (the first URL change may be an intermediate hop)
                            try {
                                page.waitForURL(u -> u.startsWith(PAYMENT_PREFIX),
                                        new Page.WaitForURLOptions()
                                                .setWaitUntil(WaitUntilState.COMMIT)
                                                .setTimeout(pageChangeTimeout));
                            } catch (TimeoutError e) {
                                throw new TicketException(
                                        "Couldn't load payment page. Maybe payment already in progress");
                            }
                            System.err.println("Reached payment page"); // the URL itself is a live payment session

                            // Wait for reply on a separate (daemon) thread
                            ExecutorService exec = Executors.newSingleThreadExecutor(r -> {
                                Thread t = new Thread(r, "mail-wait");
                                t.setDaemon(true); // never keeps the JVM alive
                                return t;
                            });
                            try {
                                Callable<Optional<Mail>> waitTask = () -> mail.waitForMail(
                                        replyMinutes, TimeUnit.MINUTES, Main::isReplyFromRecipient);
                                Future<Optional<Mail>> pending = exec.submit(waitTask);

                                Thread.sleep(2000);// wait till listener starts
                                mail.sendMailWithBytes(movie + " Payment",
                                        "Please complete payment from this link:\n" + page.url()
                                                + "\n Please reply to terminate program. Reply 'Cancel'(Without quotes. Write nothing else) to cancel this ticket. ",
                                        mailRecipients, ss,
                                        "selected-seats.png", "image/png");

                                Optional<Mail> found = pending.get();
                                if (found.isPresent()) {
                                    String reply = Objects.toString(
                                            EmailMessage.read(found.get().body).getReply(), "").trim();
                                    System.err.println("Formatted:\n" + reply);

                                    // First line only, letters only: "Cancel", "cancel." and
                                    // "Cancel\n\nSent from my phone" all count; "don't cancel" does not
                                    String first = reply.lines().findFirst().orElse("").trim();
                                    if (first.replaceAll("[^A-Za-z]", "").equalsIgnoreCase("cancel")) {
                                        if (clickButton(page, "Go back to previous page"))
                                            System.err.println("Canceled ticket");
                                    }
                                    return;
                                }
                                System.err.println("Continuing as didn't get any reply...");
                            } finally {
                                exec.shutdownNow(); // also interrupts the mail wait if we failed before get()
                            }

                            if (!tryReset(reset))
                                break;

                        } catch (TicketException | TimeoutError e) {

                            System.out.println(e.getClass().getSimpleName() + ": " + brief(e));
                            if (!tryReset(reset))
                                break; // can't get back to the list: give up on this date
                        }
                    }
                }

                System.out.println("Process took " + (System.nanoTime() - sweepStart) / 1e9 + " seconds");
                if (pollSeconds != 0)
                    Thread.sleep(pollSeconds * 1000L);
            }

        } catch (CriticalTicketException e) {
            System.err.println(e);
            try {
                mail.sendMail("Critical-Ticket-Exception in ticket_checker. Exiting...", e.toString(), mailRecipients);
            } catch (MessagingException e2) {
                System.err.println(e2);
            }
        } catch (MessagingException e) {
            System.err.println("Unable to send email.\n" + e);

        } catch (FileNotFoundException e) {
            System.err.println(e);
            try {
                mail.sendMail("Some files couldn't be found. Exiting...", e.toString(), mailRecipients);
            } catch (MessagingException e2) {
                System.err.println(e2);
            }
        } catch (Exception e) {
            e.printStackTrace();
            try {
                mail.sendMail("Some error has occured . Exiting...", e.toString(), mailRecipients);
            } catch (MessagingException e2) {
                System.err.println(e2);
            }
        } finally {
            try {
                mail.sendMail("ticket_checker exited", "Ticket checker exited", mailRecipients);
            } catch (MessagingException e) {
                System.err.println(e);
            }
        }
    }
}