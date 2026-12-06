# BankMicroservices

Fieldbank is the working name for the Nigerian NGN banking sandbox in this repository. The public website and customer portal share one origin. Customers can sign up, sign in, view an internal account number and balance, top up test funds, transfer to another Fieldbank account, simulate a withdrawal, and download a CSV statement.

![Fieldbank landing page with sign-in, signup, and a preview of the NGN account](docs/fieldbank-website.jpg)

## Deployment modes

| Mode | How it runs | Funding |
| --- | --- | --- |
| Local demo | Docker Compose at `http://localhost:8088` | Simulated NGN funds |
| Hosted demo | The same frontend and API behind an HTTPS reverse proxy, with `BANK_SECURE_COOKIES=true` | Simulated funds or optional Paystack test checkout |
| Real-money release | Requires the banking partner's approved one-company-settlement-account arrangement and the launch controls in the review | Real funds remain disabled in this build |

## Run locally

Install Docker with Compose and start Docker Desktop or the Docker daemon. From this folder, run:

```sh
sh scripts/setup-local.sh
docker compose up --build --wait
```

Open [Fieldbank](http://localhost:8088). Use two different test email addresses to try transfers. Copy the recipient's Fieldbank account number from their balance card. The included smoke test creates its own sandbox customers and checks the API:

```sh
node scripts/smoke-test.mjs
```

The setup script generates a database password in the gitignored `.env` file. Compose binds the site to loopback by default and keeps PostgreSQL on the Docker network. Use `BANK_PORT` in `.env` to change the host port. Use `docker compose down` to stop the stack and keep its data. The sandbox stores its data in the Compose `bank_data` volume.

## Paystack test checkout

The default setup credits simulated funds locally. To enable Paystack test checkout:

1. Configure an HTTPS staging origin and enter it in `BANK_PUBLIC_ORIGIN`. Route HTTPS traffic to the Compose port through your reverse proxy and set `BANK_SECURE_COOKIES=true`.
2. Enter a Paystack **test** secret in `BANK_PAYSTACK_TEST_KEY` using your private environment configuration. The app rejects live keys. Set `BANK_SANDBOX_FUNDING=false` if you want Paystack test checkout to be the only funding method.
3. For webhooks, set the Paystack test webhook URL to `https://<your-staging-host>/api/paystack/webhook`. Put the test-mode signing secret in `BANK_PAYSTACK_WEBHOOK_SECRET`. The app also supports Paystack's legacy signing header until a webhook signing secret is set.
4. Recreate the application container to apply the configuration. Open **Top up**, complete a Paystack test checkout, and check the ledger credit. Configure the webhook to test delivery independently from the browser return.

The service verifies the charge with Paystack before crediting the balance. It matches the provider reference, amount in kobo, NGN currency, test mode and successful status. The browser return and webhook can both request verification. The same payment credits the ledger once. [Paystack checkout](https://paystack.com/docs/payments/accept-payments/) · [Paystack webhooks](https://paystack.com/docs/payments/webhooks/)

## Repository layout

- `bank-core/` contains the Java 21 application, portal, versioned PostgreSQL migrations, and Dockerfile.
- `scripts/` contains the local setup command and end-to-end smoke test.
- `bank-users/`, `bank-wallet/`, `bank-transaction/`, `gateway/`, `service-registry/`, and `configserver/` are the original prototype. The Compose stack uses the new application and a fresh database. Existing users, credentials, balances, and history have no automatic migration.
- The [core banking review](docs/core-banking-review.md) covers the original modules, reference platforms, and work required for the Nigerian real-money release.
