package com.ticket_checker;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Scanner;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import com.driftt.email.EmailMessage;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Locator.FilterOptions;
import com.microsoft.playwright.Page.ScreenshotOptions;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.TimeoutError;
import com.microsoft.playwright.options.Cookie;
import com.ticket_checker.MailService.Mail;

import jakarta.mail.MessagingException;

import static java.lang.Math.*;

import java.nio.file.Paths;
import static java.lang.Integer.parseInt;
import static com.microsoft.playwright.options.AriaRole.*;
import static java.time.format.DateTimeFormatter.ofPattern;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.InputStreamReader;
import java.lang.classfile.ClassFile.Option;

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

    static LocalDate start_date,
            end_date = LocalDate.parse(Config.require("END_DATE"), ofPattern("yyyy-M-d"));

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
    // Load cookies from json file

    static String[] mailRecipients = Config.require("RECIPIENTS").split("[\\s,;]+");
    static List<Cookie> cookies = new ArrayList<>();

    static MailService mail = new MailService(
            Config.require("TICKET_CHECKER_EMAIL"),
            Config.require("TICKET_CHECKER_APP_PASSWORD"));

    static boolean clickButton(Page page, String text) {
        try {
            page.getByRole(BUTTON,
                    new Page.GetByRoleOptions().setName(text)).click(new Locator.ClickOptions().setForce(true));
            return true;
        } catch (TimeoutError e) {
            System.out.println("Error clicking " + text);
            return false;
        }
    }

    static FilterOptions locatorText(String regex) {
        return new Locator.FilterOptions()
                .setHasText(Pattern.compile("Interstellar|Inception"));
    }

    static LocalTime toLocalTime(String time) {
        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("h:mm a");
        return LocalTime.parse(time, formatter);
    }

    static int suffixToInt(String str) {
        StringBuilder sb = new StringBuilder();
        for (int k = str.length() - 1; k >= 0 && '0' <= str.charAt(k) && str.charAt(k) <= '9'; k--) {
            sb.append(str.charAt(k));
        }
        return Integer.parseInt(sb.reverse().toString());
    }

    static class Pair {
        int i, j;

        Pair(int ii, int jj) {
            i = ii;
            j = jj;
        }

        @Override
        public String toString() {
            return "(" + i + "," + j + ")";
        }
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

    static void waitForPageChange(Page page, String prevURL) throws TimeoutError {
        page.waitForURL(u -> !u.equals(prevURL),
                new Page.WaitForURLOptions().setTimeout(
                        parseInt(Config.get("PLAYWRIGHT_NAVIGATION_TIMEOUT", "30000"))));

    }

    static boolean tryReset(Supplier<Object[]> reset) {
        try {
            reset.get();
            return true;
        } catch (TimeoutError e) {
            return false;
        }
    }

    public static void main(String[] args) {

        try (Playwright pl = Playwright.create();
                Scanner cookie_file = new Scanner(new File(Config.require("COOKIE_PATH")), "UTF-8")) {
            mail.sendMail("Started ticket_checker", "Email service works!", mailRecipients);

            var browserConfig = new BrowserType.LaunchOptions();

            if (Config.get("HEADLESS", "true").equalsIgnoreCase("false"))
                browserConfig.setHeadless(false).setSlowMo(1000);
            var browser = pl.firefox().launch(
                    browserConfig);

            var context = browser.newContext();
            context.setDefaultTimeout(parseInt(Config.get("PLAYWRIGHT_DEFAULT_TIMEOUT", "5000")));
            context.setDefaultNavigationTimeout(parseInt(Config.get("PLAYWRIGHT_NAVIGATION_TIMEOUT", "30000")));
            while (cookie_file.hasNextLine()) {

                String ___ = cookie_file.nextLine().trim();
                if (___.isEmpty())
                    continue;
                var line = ___.split("\\s+");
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
            start_date = LocalDate.parse(Config.get("START_DATE"), ofPattern("yyyy-M-d", Locale.ENGLISH));
            while (true) {
                var __start = System.nanoTime();
                if (start_date == null || start_date.compareTo(LocalDate.now()) < 0)
                    start_date = LocalDate.now(ZoneId.of(Config.get("ZONE_ID", "Asia/Dhaka")));
                if (start_date.isAfter(end_date))
                    throw new CriticalTicketException("Start date or Current Date after End date");
                for (var _cur = start_date; !_cur.isAfter(end_date); _cur = _cur.plusDays(1)) {
                    final var cur = _cur;
                    Supplier<Object[]> reset = () -> {
                        page.navigate("https://starcineplex.com/showtimes");

                        String formattedDate = cur.format(DateTimeFormatter.ofPattern("dd MMM"));

                        if (!clickButton(page, formattedDate) || !clickButton(page, branch))
                            throw new TimeoutError("");

                        var movieBar = page.locator("li").filter(new Locator.FilterOptions().setHasText(movie)).last();// so
                                                                                                                       // that
                                                                                                                       // it
                                                                                                                       // returns
                                                                                                                       // the
                        // last(innermost) match
                        /* System.err.println("Found movie"); */
                        var showtimes = movieBar.locator("a.stub:has(span:has(" + format + "))");
                        try {
                            showtimes.first().waitFor(new Locator.WaitForOptions().setTimeout(5_000));
                        } catch (TimeoutError e) {
                            System.err.println("No showtimes for " + formattedDate);
                            throw e;
                        }

                        return new Object[] { showtimes, formattedDate };
                    };
                    Object[] returnValue;
                    try {
                        returnValue = reset.get();
                    } catch (TimeoutError e) {
                        continue;
                    }
                    Locator showtimes = (Locator) returnValue[0];
                    String formattedDate = (String) returnValue[1];
                    /* System.err.println("Found showtimes " + showtimes.count()); */
                    for (int i = 0; i < showtimes.count(); i++) {

                        Set<String> rollbackSeats = new HashSet<>();// To avoid duplicate
                        try {

                            var showtime = showtimes.nth(i);
                            String time;
                            try {
                                time = showtime.locator("span[class='stub__time tabular']").innerText();
                            } catch (TimeoutError e) {
                                throw new TicketException("Error extracting showtime innerText");
                            }
                            /* System.err.println(time); */
                            var showTime = toLocalTime(time);
                            if (showTime.compareTo(start_time) < 0 || showTime.compareTo(end_time) > 0)
                                continue;
                            try {
                                showtime.click();
                            } catch (TimeoutError e) {
                                throw new TicketException("Error clicking showtime " + time);
                            }
                            var allSeats = page.locator("button[data-seat-state]");
                            try {
                                allSeats.first().waitFor(new Locator.WaitForOptions().setTimeout(5_000));
                            } catch (TimeoutError e) {
                                throw new TicketException("No seats for " + formattedDate + " " + time);
                            }

                            int rows = 0, cols = 0;
                            var seats = new ArrayList<String>();

                            for (int j = 0; j < allSeats.count(); j++) {
                                String id, tmp;
                                var seat = allSeats.nth(j);
                                try {
                                    id = seat.getAttribute("data-seat-id");
                                    tmp = seat.getAttribute("aria-label");
                                } catch (TimeoutError e) {
                                    throw new TicketException("Error extracting 'allSeats' attributes");
                                }
                                int price = suffixToInt(tmp);
                                // System.err.println("Price=" + price);
                                int idrow = id.charAt(0) - 'A' + 1, idcol = suffixToInt(id);
                                if (price < minPrice || price > maxPrice || idrow <= topOffset || idcol <= leftOffset)
                                    continue;
                                if (seat.getAttribute("data-seat-state").equals("selected")) {
                                    seat.click();// unselect
                                    System.err.println("Unselected");
                                }
                                if (seat.getAttribute("data-seat-state").equals("available"))
                                    seats.add(id);
                                rows = max(idrow, rows);
                                cols = max(cols, idcol);
                            }
                            /* System.err.println(rows + " " + cols); */
                            if (rows == 0 || cols == 0)
                                throw new TicketException("Row or column size is zero");
                            boolean[][] grid = new boolean[rows][cols];
                            for (String id : seats) {
                                int idrow = id.charAt(0) - 'A' + 1, idcol = suffixToInt(id);
                                if (idrow > rows - bottomOffset || idcol > cols - rightOffset)
                                    continue;
                                grid[idrow - 1][idcol - 1] = true;
                            }

                            var selectedSeats = solveGrid(grid);
                            System.err.println(selectedSeats);
                            if (selectedSeats.size() != targetSeats) {
                                throw new TicketException("Not enough seats found");
                            }
                            int cnt = 0;

                            for (Pair p : selectedSeats) {
                                String seatId = "" + (char) (p.i + 'A') + (1 + p.j);
                                /* System.err.print(seatId + " "); */
                                try {
                                    var seatbutton = page
                                            .locator("button[data-seat-id='" + seatId + "']");
                                    if (seatbutton.getAttribute("data-seat-state").equals("available")) {
                                        seatbutton.click();
                                        rollbackSeats.add(seatId);

                                    }
                                    /* System.err.println(seatbutton.getAttribute("data-seat-state")); */

                                    if (seatbutton.getAttribute("data-seat-state").equals("selected")) {
                                        cnt++;
                                        rollbackSeats.add(seatId);
                                    } else
                                        break;
                                } catch (TimeoutError e) {
                                    break;
                                }
                            }
                            if (cnt != targetSeats) {
                                throw new TicketException("Couldn't select all seats");
                            }
                            rollbackSeats.clear();
                            byte[] ss = page.screenshot();

                            String before = page.url();

                            page.locator("button:has-text('Continue')").click();

                            try {
                                waitForPageChange(page, before);
                            } catch (TimeoutError e) {
                                throw new TicketException("Page didn't change after Continue");
                            }

                            if (page.url().startsWith("https://starcineplex.com/login")) {
                                throw new CriticalTicketException("Your cookies may be expired");
                            }
                            page.locator("input[id='tenant-terms-accept']").check();
                            page.locator("input[id='tenant-checkout-phone']").fill(phone);
                            before = page.url();
                            page.locator("button[aria-label^='Pay']").click();

                            try {
                                waitForPageChange(page, before);
                            } catch (TimeoutError e) {
                                throw new TicketException("Page didn't change after Pay");
                            }
                            System.err.println("Current URL: " + page.url());
                            if (!page.url().startsWith("https://pay.sslcommerz.com/")) {
                                throw new TicketException(
                                        "Couldnt load payment url. Maybe payment already in progress");
                            }

                            // Wait for reply
                            // Run on separate thread
                            ExecutorService exec = Executors.newSingleThreadExecutor();
                            Future<Optional<Mail>> pending = exec
                                    .submit(() -> mail.waitForMail(parseInt(Config.get("REPLY_TIMEOUT", "10")),
                                            TimeUnit.MINUTES, new Predicate<MailService.Mail>() {
                                                // "Alice Smith <alice@example.com>" -> "alice@example.com"
                                                private static String addressOf(String sender) {
                                                    int lt = sender.lastIndexOf('<');
                                                    int gt = sender.lastIndexOf('>');
                                                    String address = (lt >= 0 && gt > lt) ? sender.substring(lt + 1, gt)
                                                            : sender;
                                                    return address.trim().toLowerCase();
                                                }

                                                @Override
                                                public boolean test(Mail m) {
                                                    for (String r : mailRecipients)
                                                        if (r.equalsIgnoreCase(addressOf(m.sender)))
                                                            return true;

                                                    return false;
                                                }

                                            }));
                            Thread.sleep(2000);// wait till listener starts
                            mail.sendMailWithBytes(movie + " Payment",
                                    "Please complete payment from this link:\n" + page.url()
                                            + "\n Please reply to terminate program. Reply 'Cancel'(Without quotes. Write nothing else) to cancel this ticket. ",
                                    mailRecipients, ss,
                                    "selected-seats.png", "image/png");
                            try {
                                var found = pending.get();
                                if (!found.isEmpty()) {
                                    // System.err.println("Your reply:\n" + found.get().body);
                                    String reply = EmailMessage.read(found.get().body)
                                            .getReply()
                                            .trim();
                                    System.err.println("Formatted:\n" + reply);
                                    if (reply.equalsIgnoreCase("cancel")) {

                                        if (clickButton(page, "Go back to previous page"))
                                            System.err.println("Canceled ticket");

                                    }
                                    return;
                                }
                                System.err.println("Continuing as didn't get any reply...");
                            } finally {
                                exec.shutdown();
                            }
                            reset.get();
                        } catch (TicketException e) {

                            System.out.println(e);
                            /*
                             * if (!rollbackSeats.isEmpty()) {
                             * System.out.println("Unlocking selected seats");
                             * for (String seatId : rollbackSeats) {
                             * try {
                             * page.locator("button[data-seat-id='" + seatId + "']")
                             * .click();
                             * } catch (TimeoutError e2) {
                             * System.out.println("Error unlocking " + seatId);
                             * break;
                             * }
                             * }
                             * rollbackSeats.clear();
                             * }
                             */
                            reset.get();
                        }
                    }
                }
                var __end = System.nanoTime();
                double diffSec = (__end - __start) / 1e9;
                System.out.println("Process took " + diffSec + " seconds");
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
            System.err.println(e);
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