# Phiggy Bank — Google Play Store graphics

Final, upload-ready assets live in this folder. Sources are in `build/` and can be
re-rendered at any time with `python3 build/render.py`.

## Upload mapping (Google Play Console → Grow → Store presence → Main store listing)

| File | Console slot | Required spec |
|---|---|---|
| `play-icon-512.png` | App icon | 512 × 512 px, 32-bit PNG |
| `feature-graphic-1024x500.png` | Feature graphic | 1024 × 500 px, PNG/JPEG |
| `phone-screenshot-1-1080x1920.png` | Phone screenshots (1st) | 1080 × 1920 px, 9:16 |
| `phone-screenshot-2-1080x1920.png` | Phone screenshots (2nd) | 1080 × 1920 px, 9:16 |
| `phone-screenshot-3-1080x1920.png` | Phone screenshots (3rd) | 1080 × 1920 px, 9:16 |
| `phone-screenshot-4-1080x1920.png` | Phone screenshots (4th) | 1080 × 1920 px, 9:16 |
| `phone-screenshot-5-1080x1920.png` | Phone screenshots (5th) | 1080 × 1920 px, 9:16 |
| `phone-screenshot-6-1080x1920.png` | Phone screenshots (6th) | 1080 × 1920 px, 9:16 |
| `icon-master-1024.png` | (not uploaded — master for the icon) | 1024 × 1024 px |

Play needs 2–8 phone screenshots; all six are listed above in intended order.

## What each screenshot shows

1. **A piggy bank for the whole family** — child dashboard: big balance, Deposit/Withdraw,
   recent transactions. (First impression / hero shot.)
2. **Log savings in seconds** — child dashboard with the Deposit dialog open.
3. **Parents see it all** — adult dashboard listing three linked children.
4. **Deposit from anywhere** — adult dashboard with the "Deposit for Mia Johnson" bottom sheet.
5. **Every change, instantly shared** — notifications feed (in-app alerts + SMS mention).
6. **Safe and simple by design** — Create account screen (child/adult, linked adult, no email).

## Design notes

- Uses the app's real Material 3 palette: berry `#94234E` on cream `#FFF8ED`, plus
  the launcher-icon pink `#FF89AA` and coin gold `#F9B632`.
- The app UI inside the phone frames is a 1:1 HTML recreation of the Compose screens in
  `app/src/main/java/com/bitester/phiggybank/` (same strings: "Hi, Mia", "My balance",
  "Linked children", "Deposit for …", "Phiggy Bank: Mia deposit of $5.00 by mia.").
  No real accounts or PII are shown — sample names only.
- Fonts: Baloo 2 (display), Nunito (marketing copy), Roboto (inside-app UI); all SIL OFL,
  bundled in `build/fonts/`.

## Regenerating

```bash
cd phiggy-bank/store-assets/build
python3 render.py            # render everything (~20 s)
python3 render.py shot3      # render only matching jobs
```

Requires `google-chrome` (or `chromium`) and Pillow. Rendering is headless Chrome
(icon and feature graphic are supersampled at 2× and downscaled with Lanczos).

## Suggested listing copy (optional)

**Short description (≤ 80 chars)**
> Kids' savings tracker: a digital piggy bank the whole family can see.

**Full description (draft)**
> Phiggy Bank is a digital piggy bank for kids and the grown-ups who cheer them on.
>
> Kids get a simple dashboard with their balance, one-tap Deposit and Withdraw buttons,
> and a running list of every transaction. Parents and guardians link to their children
> and see all of their balances in one place, can record a deposit for any child, and
> get a notification every time money goes in or out — in the app, with optional SMS
> alerts too.
>
> Simple by design: just a username and password. No email address, no bank details,
> no real money. Phiggy Bank tracks pretend savings so kids can practise smart money
> habits safely.

> Note: the in-app launcher icon (`app/src/main/res/drawable/ic_launcher_foreground.xml`)
> is still the original small vector. Say the word if you want it swapped to match the
> new pink piggy illustration used in the Play icon.
