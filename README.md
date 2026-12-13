<p align="center"><img src="assets/icon.png" alt="Artha icon" width="96" height="96"></p>

<h1 align="center">Artha</h1>

Artha helps people in Indonesia understand their spending on rooted Android phones. When you open the app, it collects transactions from supported banking, shopping, and ride apps, removes duplicates, and groups spending by category.

## Features

- **Transactions:** One timeline of transfers, expenses and income, deduplicated across providers.
- **Analysis:** Monthly expenses and income by category, compared with the previous month. Expenses and income have separate category lists.
- **Category review:** Step through uncategorized transactions with back and undo, or categorize a whole month by merchant.
- **AI categorization (optional):** Bring your own OpenAI-compatible endpoint. Merchant names and amounts are sent to it, so it is off until you configure it.
- **Sync (optional):** Two-way sync between your devices through a Cloudflare Worker you deploy yourself, encrypted on the phone.
- **Web and MCP (with sync):** Use Artha in a browser, and optionally let an AI assistant read and edit your payments.
- **Export and import:** JSONL backup of your ledger and edits.
- **Homescreen widgets:** Recent transactions and monthly spending.

## Providers

- **Bank Jago:** Reads and decrypts transaction history cached by the Jago app using root access.
- **Shopee (Marketplace, Food & Digital Products):** Uses the app's saved session cookies to fetch order history and match Jago payments.
- **Gojek & GoPay:** Imports locally saved Gojek orders and payments identified in Jago history.
- **Grab:** Decrypts the app's local session to fetch ride routes, GrabFood orders, and GrabPay history directly.

## Sync

Deploy the Worker to your own Cloudflare account (the free plan works); there is no configuration to edit, and it appears at `artha.<your-subdomain>.workers.dev`. Pick one:

- [Deploy to Cloudflare](https://deploy.workers.cloudflare.com/?url=https://github.com/bgwastu/artha/tree/main/sync).
- From your machine: `cd sync && npm ci && npx wrangler deploy`.
- From GitHub Actions: fork this repository, enable Actions, add the repository secret `CLOUDFLARE_API_TOKEN` ([create it](https://dash.cloudflare.com/?to=/:account/api-tokens&permissionGroupKeys=%5B%7B%22key%22%3A%22workers_scripts%22%2C%22type%22%3A%22edit%22%7D%2C%7B%22key%22%3A%22account_settings%22%2C%22type%22%3A%22read%22%7D%5D&name=artha-github-actions); also add `CLOUDFLARE_ACCOUNT_ID` if the token can reach several accounts) and run the **Web** workflow. After that, pushes to `main` that change `sync/` or `core/` are tested and deployed.

A Worker deployed earlier is named `artha-sync`; add `--name artha-sync` to keep updating it.

Enter the address in **Settings > Sync** on your first phone; that phone owns the Worker. To add another phone, enter the same address there and scan the code it shows with **Link a device** on a phone that already syncs. Each device can be logged out from that list. If every linked device is lost, the data cannot be decrypted: delete the Worker and deploy it again. If your Worker was deployed before device linking existed, deploy it again.

Open the Worker's address in a browser and scan its code the same way to see your payments on the web, change their categories and notes, manage your category lists and edit the AI's personal context. They are decrypted in the browser by the Rust core in `core/`; the Worker only stores encrypted data. After changing `core/`, run `npm run build:web` in `sync/` (needs Rust with the `wasm32-unknown-unknown` target and `wasm-bindgen-cli` 0.2.130) and commit `public/pkg` and `core.sha256`.

To connect an AI assistant, turn on MCP on the Sync screen (or in the web app's Settings) and copy the link. It can search and summarize payments, and change their categories, types and notes, your category lists and the AI knowledge text; amounts and dates stay as imported. It is off by default. The link carries your key and the Worker decrypts your data to answer, so anyone with the link can read and edit; turning MCP off ends it.

## Build

Use JDK 21: `./gradlew -p artha testDebugUnitTest assembleDebug`. Reading provider data needs root. Test the Rust core with `cargo test --manifest-path core/Cargo.toml`.

For demos, `./gradlew -p artha assembleDemo` builds "Artha Demo" (`net.wastu.artha.demo`). It installs beside the real app with its own empty data, rebuilds itself each day with a year of invented transactions ending today, and never syncs, so your real ledger is not touched.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="assets/thumbnail-dark.png">
  <source media="(prefers-color-scheme: light)" srcset="assets/thumbnail-light.png">
  <img src="assets/thumbnail-light.png" alt="Artha transaction timeline, spending analysis, and transaction details with demo data">
</picture>

AI disclosure: Human validated.

Licensed under [GPL-3.0](LICENSE).
