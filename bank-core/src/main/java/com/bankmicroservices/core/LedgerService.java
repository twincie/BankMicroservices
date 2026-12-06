package com.bankmicroservices.core;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
class LedgerService {
    private static final UUID CLEARING = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final Pattern AMOUNT = Pattern.compile("(0|[1-9][0-9]{0,6})(\\.[0-9]{1,2})?");
    private static final Pattern ACCOUNT_NUMBER = Pattern.compile("9[0-9]{9}");
    private static final int PAGE_SIZE = 20;
    private static final int STATEMENT_LIMIT = 10_000;
    private static final String POSTING_FIELDS = """
            SELECT j.position, j.reference, j.kind, j.amount_minor, j.posted_at, j.debit_id, j.credit_id,
                   debit.account_number AS debit_number, credit.account_number AS credit_number
            FROM journal_posting j
            JOIN ledger_account debit ON debit.id = j.debit_id
            JOIN ledger_account credit ON credit.id = j.credit_id
            """;

    private final JdbcClient db;
    private final boolean sandboxFunding;

    LedgerService(JdbcClient db, @Value("${bank.sandbox-funding}") boolean sandboxFunding) {
        this.db = db;
        this.sandboxFunding = sandboxFunding;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Dashboard dashboard(UUID customer, long before) {
        Account account = customerAccount(customer);
        var postings = history(account.id(), before, null, null, PAGE_SIZE + 1);
        boolean hasMore = postings.size() > PAGE_SIZE;
        var page = hasMore ? postings.subList(0, PAGE_SIZE) : postings;
        String cursor = hasMore ? Long.toString(page.getLast().position()) : null;
        return new Dashboard(account.accountNumber(), money(balance(account.id())), "NGN", sandboxFunding,
                page.stream().map(posting -> movement(account.id(), posting)).toList(), cursor);
    }

    @Transactional(readOnly = true)
    String statement(UUID customer, LocalDate from, LocalDate to) {
        if (from == null || to == null || from.isAfter(to) || to.isAfter(from.plusYears(1))
                || from.getYear() < 2000 || to.getYear() > 9999) {
            throw ApiException.invalid("Choose a valid date range of up to one year.");
        }
        Account account = customerAccount(customer);
        var entries = history(account.id(), Long.MAX_VALUE, from.atStartOfDay().atOffset(ZoneOffset.UTC),
                to.plusDays(1).atStartOfDay().atOffset(ZoneOffset.UTC), STATEMENT_LIMIT + 1);
        if (entries.size() > STATEMENT_LIMIT) {
            throw ApiException.invalid("This statement has too many entries. Choose a shorter date range.");
        }
        var csv = new StringBuilder("posted_at_utc,reference,type,direction,amount,currency,counterparty\r\n");
        for (Posting posting : entries) {
            Movement entry = movement(account.id(), posting);
            csv.append(entry.postedAt()).append(',').append(entry.reference()).append(',')
                    .append(entry.kind()).append(',').append(entry.direction()).append(',')
                    .append(entry.amount()).append(",NGN,")
                    .append(entry.counterparty() == null ? "" : entry.counterparty()).append("\r\n");
        }
        return csv.toString();
    }

    @Transactional
    Movement post(UUID customer, Kind kind, String amount, String destination, UUID key) {
        if (kind != Kind.TRANSFER && !sandboxFunding) {
            throw new ApiException(HttpStatus.FORBIDDEN, "Sandbox funding is disabled.");
        }
        return recordPosting(customer, kind, parseAmount(amount), destination, key);
    }

    // Called only after a persisted checkout has been verified against Paystack's API.
    @Transactional
    Movement creditPaystack(UUID customer, long minor, UUID key) {
        return recordPosting(customer, Kind.PAYSTACK_TOP_UP, minor, null, key);
    }

    private Movement recordPosting(UUID customer, Kind kind, long minor, String destination, UUID key) {
        Account own = customerAccount(customer);
        UUID peer = switch (kind) {
            case TRANSFER -> recipient(destination, own);
            case SANDBOX_TOP_UP, SANDBOX_WITHDRAWAL, PAYSTACK_TOP_UP -> CLEARING;
        };
        boolean topUp = kind == Kind.SANDBOX_TOP_UP || kind == Kind.PAYSTACK_TOP_UP;
        UUID debit = topUp ? peer : own.id();
        UUID credit = topUp ? own.id() : peer;

        // Lock both accounts in database order. All writes touching either account take the same locks.
        db.sql("SELECT id FROM ledger_account WHERE id IN (:debit, :credit) ORDER BY id FOR UPDATE")
                .param("debit", debit).param("credit", credit).query(UUID.class).list();
        var existing = db.sql(POSTING_FIELDS + """
                 WHERE j.actor_id = :customer AND j.idempotency_key = :key
                    AND (j.kind = 'PAYSTACK_TOP_UP') = :paystack
                """).param("customer", customer).param("key", key)
                .param("paystack", kind == Kind.PAYSTACK_TOP_UP).query(Posting.class).optional();
        if (existing.isPresent()) {
            Posting posting = existing.get();
            if (posting.kind() != kind || posting.amountMinor() != minor
                    || !debit.equals(posting.debitId()) || !credit.equals(posting.creditId())) {
                throw new ApiException(HttpStatus.CONFLICT, "This request key belongs to a different movement.");
            }
            return movement(own.id(), posting);
        }

        if (!topUp && balance(own.id()) < minor) {
            throw new ApiException(HttpStatus.CONFLICT, "Your available balance is too low for this amount.");
        }
        UUID reference = UUID.randomUUID();
        db.sql("""
                INSERT INTO journal_posting
                    (reference, actor_id, idempotency_key, debit_id, credit_id, kind, amount_minor)
                VALUES (:reference, :customer, :key, :debit, :credit, :kind, :amount)
                """).param("reference", reference).param("customer", customer).param("key", key)
                .param("debit", debit).param("credit", credit).param("kind", kind.name()).param("amount", minor).update();
        Posting posted = db.sql(POSTING_FIELDS + " WHERE j.reference = :reference")
                .param("reference", reference).query(Posting.class).single();
        return movement(own.id(), posted);
    }

    private Account customerAccount(UUID customer) {
        return db.sql("SELECT id, account_number FROM ledger_account WHERE customer_id = :customer")
                .param("customer", customer).query(Account.class).single();
    }

    private UUID recipient(String destination, Account own) {
        if (destination == null || !ACCOUNT_NUMBER.matcher(destination).matches()) {
            throw ApiException.invalid("Enter a valid 10-digit sandbox account number.");
        }
        if (destination.equals(own.accountNumber())) {
            throw ApiException.invalid("Enter another customer's account number.");
        }
        return db.sql("SELECT id FROM ledger_account WHERE account_number = :account AND kind = 'CUSTOMER'")
                .param("account", destination).query(UUID.class).optional()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "The destination account was not found."));
    }

    private long balance(UUID account) {
        return db.sql("""
                SELECT COALESCE(SUM(CASE WHEN credit_id = :account THEN amount_minor ELSE -amount_minor END), 0)
                FROM journal_posting WHERE debit_id = :account OR credit_id = :account
                """).param("account", account).query(Long.class).single();
    }

    private List<Posting> history(UUID account, long before, OffsetDateTime from, OffsetDateTime to, int limit) {
        return db.sql(POSTING_FIELDS + """
                 WHERE (j.debit_id = :account OR j.credit_id = :account)
                    AND j.position < :before
                    AND (CAST(:from AS timestamptz) IS NULL OR j.posted_at >= :from)
                    AND (CAST(:to AS timestamptz) IS NULL OR j.posted_at < :to)
                 ORDER BY j.position DESC
                 LIMIT :limit
                """).param("account", account).param("before", before)
                .param("from", from, java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
                .param("to", to, java.sql.Types.TIMESTAMP_WITH_TIMEZONE).param("limit", limit)
                .query(Posting.class).list();
    }

    static long parseAmount(String amount) {
        if (amount == null || !AMOUNT.matcher(amount).matches()) {
            throw ApiException.invalid("Enter an amount with at most two decimal places.");
        }
        long minor = new BigDecimal(amount).movePointRight(2).longValueExact();
        if (minor < 1 || minor > 100_000_000) {
            throw ApiException.invalid("Enter an amount from ₦0.01 to ₦1,000,000.00.");
        }
        return minor;
    }

    private static Movement movement(UUID own, Posting posting) {
        boolean incoming = own.equals(posting.creditId());
        return new Movement(posting.reference(), posting.kind(), incoming ? "CREDIT" : "DEBIT",
                money(posting.amountMinor()), incoming ? posting.debitNumber() : posting.creditNumber(),
                posting.postedAt().withOffsetSameInstant(ZoneOffset.UTC));
    }

    private static String money(long minor) {
        return BigDecimal.valueOf(minor, 2).toPlainString();
    }

    enum Kind { TRANSFER, SANDBOX_TOP_UP, SANDBOX_WITHDRAWAL, PAYSTACK_TOP_UP }

    record Dashboard(String accountNumber, String balance, String currency, boolean sandboxFunding,
                     List<Movement> transactions, String nextCursor) {}
    record Movement(UUID reference, Kind kind, String direction, String amount, String counterparty,
                    OffsetDateTime postedAt) {}
    private record Account(UUID id, String accountNumber) {}
    private record Posting(long position, UUID reference, Kind kind, long amountMinor, OffsetDateTime postedAt,
                           UUID debitId, UUID creditId, String debitNumber, String creditNumber) {}
}
