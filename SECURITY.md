# Security policy

## Supported versions

Only the latest release gets fixes. Update from inside the app (*Settings › About › Check for updates*) or from the [releases page](https://github.com/hasibullakhan/TeleEndless/releases/latest).

## Reporting a problem

Please do **not** post security problems in a public issue.

1. Use GitHub's private report: [Report a vulnerability](https://github.com/hasibullakhan/TeleEndless/security/advisories/new).
2. Or email <contact@teleendless.com>.
3. If neither works, open an issue that only says you found a security problem (no details), and the developer will contact you.

Please include the TeleEndless version, your Android version, what you did, and what happened. Never send your Telegram login code, your Vault password or your Vault recovery code, to anyone.

## What TeleEndless protects, and what it does not

- TeleEndless talks directly to Telegram (TDLib). There is no TeleEndless server. Your files live in your own Telegram account, so they are only as safe as that account. Turn on Telegram's 2-step verification.
- The **Vault** is end-to-end encrypted on your phone (AES-256-GCM, key locked by your password and a recovery code). Drive and Gallery files are normal Telegram files and are not end-to-end encrypted.
- Drive's optional encryption and the old hidden "Secure Storage" use, since 3.12.0, a random key per Telegram account, stored in that account's Saved Messages. Anyone with access to the Telegram account can use it, and files encrypted before 3.12.0 keep the old key that was the same in every install. Treat them as "hidden from the Telegram app", not as strong protection.
- The cache databases on the phone are not encrypted.

The full list is in the [README](README.md), section "Honest limitations".
