package com.bankmicroservices.core;

import java.util.UUID;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
class PaystackService {
    private static final Logger LOG = LoggerFactory.getLogger(PaystackService.class);
    private static final Pattern REFERENCE = Pattern.compile("fb-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private static final String CHECKOUT = """
            SELECT id, reference, customer_id, amount_minor, checkout_url, journal_reference
            FROM paystack_checkout
            """;

    private final JdbcClient db;
    private final TransactionTemplate transaction;
    private final PaystackClient client;
    private final LedgerService ledger;

    PaystackService(JdbcClient db, TransactionTemplate transaction, PaystackClient client, LedgerService ledger) {
        this.db = db;
        this.transaction = transaction;
        this.client = client;
        this.ledger = ledger;
    }

    boolean enabled() {
        return client.enabled();
    }

    Checkout start(IdentityService.Customer customer, String amount, UUID key) {
        requireEnabled();
        long minor = LedgerService.parseAmount(amount);
        if (minor < 10_000) {
            throw ApiException.invalid("Paystack test top-ups start at ₦100.00.");
        }
        db.sql("""
                INSERT INTO paystack_checkout (id, reference, customer_id, request_key, amount_minor)
                VALUES (:id, :reference, :customer, :key, :amount)
                ON CONFLICT (customer_id, request_key) DO NOTHING
                """).param("id", UUID.randomUUID()).param("reference", "fb-" + UUID.randomUUID())
                .param("customer", customer.id()).param("key", key).param("amount", minor).update();

        return transaction.execute(status -> {
            Intent intent = db.sql(CHECKOUT + " WHERE customer_id = :customer AND request_key = :key FOR UPDATE")
                    .param("customer", customer.id()).param("key", key).query(Intent.class).single();
            if (intent.amountMinor() != minor) {
                throw new ApiException(HttpStatus.CONFLICT, "This request key belongs to a different checkout amount.");
            }
            if (intent.checkoutUrl() != null) {
                return new Checkout(intent.reference(), intent.checkoutUrl());
            }
            // The checkout's lock serializes retries. No ledger account is held during the provider call.
            String url = client.initialize(customer.email(), intent.reference(), minor);
            db.sql("UPDATE paystack_checkout SET checkout_url = :url WHERE id = :id")
                    .param("url", url).param("id", intent.id()).update();
            return new Checkout(intent.reference(), url);
        });
    }

    CheckoutStatus verify(UUID customerId, String reference) {
        requireEnabled();
        if (!knownFormat(reference)) {
            throw unknownReference();
        }
        Intent intent = db.sql(CHECKOUT + " WHERE reference = :reference AND customer_id = :customer")
                .param("reference", reference).param("customer", customerId).query(Intent.class).optional()
                .orElseThrow(PaystackService::unknownReference);
        return verifyIntent(intent);
    }

    void queue(String reference) {
        if (knownFormat(reference)) {
            db.sql("""
                    UPDATE paystack_checkout SET next_verification_at = now()
                    WHERE reference = :reference AND journal_reference IS NULL AND next_verification_at IS NULL
                    """).param("reference", reference).update();
        }
    }

    @Scheduled(fixedDelayString = "PT4S")
    void receiveQueuedPayments() {
        if (!enabled()) {
            return;
        }
        var due = db.sql(CHECKOUT + """
                 WHERE journal_reference IS NULL AND next_verification_at <= now()
                 ORDER BY next_verification_at LIMIT 8
                """).query(Intent.class).list();
        for (Intent intent : due) {
            int claimed = db.sql("""
                    UPDATE paystack_checkout
                    SET next_verification_at = CASE WHEN created_at > now() - interval '7 days'
                        THEN now() + interval '1 minute' ELSE NULL END
                    WHERE id = :id AND journal_reference IS NULL AND next_verification_at <= now()
                    """).param("id", intent.id()).update();
            if (claimed == 0) {
                continue;
            }
            try {
                verifyIntent(intent);
            } catch (ApiException error) {
                LOG.warn("Paystack verification deferred for {} ({})", intent.reference(), error.status.value());
            }
        }
    }

    private CheckoutStatus verifyIntent(Intent intent) {
        if (intent.journalReference() != null) {
            return new CheckoutStatus("credited", intent.journalReference());
        }
        PaystackClient.VerifiedCharge charge = client.verify(intent.reference(), intent.amountMinor());
        if (charge == null) {
            return new CheckoutStatus("pending", null);
        }
        return transaction.execute(status -> {
            Intent locked = db.sql(CHECKOUT + " WHERE id = :id FOR UPDATE")
                    .param("id", intent.id()).query(Intent.class).single();
            if (locked.journalReference() != null) {
                return new CheckoutStatus("credited", locked.journalReference());
            }
            var posting = ledger.creditPaystack(locked.customerId(), locked.amountMinor(), locked.id());
            db.sql("""
                    UPDATE paystack_checkout SET provider_charge_id = :charge,
                        journal_reference = :journal, next_verification_at = NULL
                    WHERE id = :id
                    """).param("charge", charge.id()).param("journal", posting.reference())
                    .param("id", locked.id()).update();
            return new CheckoutStatus("credited", posting.reference());
        });
    }

    void requireEnabled() {
        if (!enabled()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "Paystack test checkout is disabled.");
        }
    }

    private static boolean knownFormat(String reference) {
        return reference != null && REFERENCE.matcher(reference).matches();
    }

    private static ApiException unknownReference() {
        return new ApiException(HttpStatus.NOT_FOUND, "This checkout was not found on your account.");
    }

    record Checkout(String reference, String authorizationUrl) {}
    record CheckoutStatus(String status, UUID journalReference) {}
    private record Intent(UUID id, String reference, UUID customerId, long amountMinor, String checkoutUrl,
                          UUID journalReference) {}
}
