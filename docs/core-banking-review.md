# Core banking review

The original repository at `a577a87` is a Spring Cloud wallet prototype. The new release is a Docker-deployable NGN sandbox. The selected live account model is one company settlement account with a separate Fieldbank balance for every customer.

## Original repository

| Component | What it does | Release findings |
| --- | --- | --- |
| `bank-users` | Signup, sign-in, token issuance, and profile management | Registration creates a wallet through an HTTP call before completing the user write. It has no recovery workflow for a partial signup. JWT key material is checked in, token types are not enforced consistently, and the prototype lacks email verification, MFA, and account recovery. |
| `bank-wallet` | Account details, balance updates, top-ups, withdrawals, transfers, and fees | Balance changes and transaction calls occur in separate writes. Transfers can partially apply, concurrent debits can see the same opening balance, and no idempotency key protects retries. Self-service top-ups have no payment confirmation. The special fee wallet is coupled to customer money movement. |
| `bank-transaction` | Transaction CRUD and date-range statement queries | Existing records can be edited and deleted. The service trusts wallet and role headers and has no append-only accounting model. Statement output derives from those mutable records. |
| `gateway` | Spring Cloud Gateway routes and JWT validation | Downstream services depend on identity headers and on the gateway being the sole ingress. The legacy Compose file publishes those services separately. Route exemptions use path substring matching and token configuration is shared in source. |
| `service-registry` and `configserver` | Eureka discovery and Git-backed configuration | These introduce dependencies for a single-host deployment. The configuration server references a separate Git URL. The new stack uses Compose DNS and explicit environment configuration. |
| Legacy Compose, build, and tests | Prebuilt images, service dependencies and context-load tests | The original Compose stack relied on remote prebuilt images, exposed infrastructure ports, included checked-in defaults, and did not build from the checkout. Tests provided no coverage for payment verification, concurrency, idempotency, or recovery. |

The review covered the tracked Java services, configs, database models, API entry points, and deployment/test files. The legacy services were reviewed statically. If any original credentials were reused in a real environment, rotate them because they are present in repository history. A legacy cutover needs a reconciled export, verified opening balances and liabilities, and a documented account or password transition.

## Reference platforms

- **Apache Fineract** puts customer records, savings and lending products, accounting, and reports alongside operational controls. Those are separate product scopes after a reliable wallet ledger. [Fineract platform documentation](https://fineract.apache.org/docs/stable/)
- **Formance** documents double-entry posting and separate retry and business identifiers. Fieldbank uses an equal debit and credit in each posting, a customer-scoped request key, and a unique Paystack charge ID. [Formance API conventions](https://docs.formance.com/reference/api/conventions)
- **TigerBeetle** models immutable transfers and separate reserve, post and void phases. Fieldbank implements immutable posted entries. External payouts will need funds reservation, reversal, and a lifecycle that can survive delayed provider responses. [TigerBeetle transfer model](https://docs.tigerbeetle.com/reference/transfer/)
- **Mojaloop** treats cross-provider transfers and settlement as distinct workflows. Fieldbank's internal transfers stay in the core ledger, while an external payment or settlement requires its own provider reference, state and reconciliation. [Mojaloop settlement design](https://docs.mojaloop.io/legacy/mojaloop-technical-overview/central-settlements/oss-settlement-fsd.html)

## Implemented architecture

A new `bank-core` service serves customer identity and the single web portal, while a separate ledger module owns postings and balances. Keeping the ledger and checkout finalization in one database transaction allows a balance to move only with its corresponding journal entry. The service uses PostgreSQL migrations and a new schema. The original modules are preserved for review.

Each journal row represents one debit and one equal credit in NGN kobo. Customer liability accounts have a credit-normal balance. The sandbox clearing account has a debit-normal balance. Account rows are locked in a consistent order before writes and funds checks. Dashboard balances are derived from postings. Requests with the same key and inputs replay the original posting. The database rejects updates, deletes, and truncation on the journal through ordinary SQL operations.

Paystack checkouts have persisted references and amounts. The webhook authenticates the raw body and durably schedules verification. Both verification paths share the same finalization transaction. The app supports Paystack test checkout only. Simulated withdrawals reduce the sandbox balance and make no payout.

## Nigerian real-money release

**Selected model.** Use a company settlement account and maintain a distinct ledger liability for each customer. Paystack settles eligible collections to the business payout account on record. Fieldbank's internal account numbers are identifiers for its ledger accounts. Confirm the approved custody and settlement arrangement with a licensed Nigerian partner before accepting customer funds. [Paystack settlement account requirements](https://support.paystack.com/en/articles/2125314) · [CBN payment service provider categories](https://www.cbn.gov.ng/PaymentsSystem/PSPs.html)

| Workstream | Required before real-money launch |
| --- | --- |
| Funding and settlement | Confirm Paystack supports the approved wallet funding use case. Confirm the company settlement account, permitted rails, and who holds customer funds. Create distinct processor receivable, bank cash, fees, and chargeback accounts and reconcile processor settlements to bank statements daily. Build dispute, refund, and unmatched settlement queues. |
| Customer onboarding | Confirm the partner's KYC tiers, transaction limits, consent, and data retention requirements. Prembly is the proposed KYC provider for Nigerian BVN and NIN checks. Add email verification, recovery, MFA, identity review, and access controls over verification data. |
| Payouts and controls | Implement approved external payouts with reserve, release, and settlement states. Define tier and velocity limits, sanctions/AML monitoring, account freezes, compensating entries, and dual approval for operational adjustments. Restrict and audit staff access. |
| Deployment and recovery | Select an HTTPS staging and production environment, secret storage, least-privilege runtime database credentials, monitoring and alerting. Validate load and failure behavior and run a backup and restore drill. Keep staging and production data and credentials separate. |
| Additional products | Define savings, lending, cards, or multi-currency only after funding, payout and reconciliation controls are established. |

Prembly documents Nigerian BVN and NIN verification. Provider selection still depends on partner approval, coverage, pricing, and data-processing terms. [Prembly KYC documentation](https://docs.prembly.com/guides/products/verification/kyc)
