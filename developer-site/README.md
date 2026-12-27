# Aircast developer website

Static site for the Aircast developer presence. Hosts:

- Landing page (`index.html`). Shows when someone visits the bare domain.
- `app-ads.txt`. AdMob's app-ads.txt verification file. MUST be served at the ROOT of the deployed domain. AdMob's crawler fetches `https://<your-domain>/app-ads.txt` and matches the publisher ID.
- `aircast/privacy.html`. Privacy policy. The Play Store listing's "Privacy policy URL" field should point here once deployed.

## Why this exists

AdMob requires a developer website to verify your app for serving ads. The website's `/app-ads.txt` file must contain a line matching your AdMob publisher ID. Google Sites pages don't expose the root path, so app-ads.txt can't live there. This folder is meant to be deployed to a host that gives you root-level URL control.

## Deploy options (pick one)

### Option A: Netlify drag-and-drop (fastest, 2 minutes)

1. Sign up at https://app.netlify.com (Google login works).
2. Drag the entire `developer-site/` folder onto the Netlify dashboard.
3. Netlify assigns a random subdomain like `cosmic-firefly-12345.netlify.app`. Rename it under Site settings → Change site name → pick something like `aircast` → site is now at `https://aircast.netlify.app`.
4. Verify: visit `https://aircast.netlify.app/app-ads.txt`. You should see the AdMob line.
5. Optional: set a redirect rule for `/` → cleaner browsing if Netlify defaults aren't great.

### Option B: GitHub Pages user site (clean URL, 5 minutes)

1. Create a new public GitHub repo named EXACTLY `<your-github-username>.github.io` (so `vikasdc.github.io`).
2. Copy the contents of `developer-site/` into that repo's root.
3. Push to `main` (default branch).
4. Repo settings → Pages → Source: `main` branch, root folder. Save.
5. Wait 1 or 2 minutes for GitHub to publish.
6. Site goes live at `https://vikasdc.github.io`. Verify `https://vikasdc.github.io/app-ads.txt`.

### Option C: Cloudflare Pages (3 minutes)

1. Sign up at https://pages.cloudflare.com.
2. Create new project → "Direct Upload" → drag the `developer-site/` folder.
3. Cloudflare assigns `<project-name>.pages.dev`. Site goes live in seconds.
4. Verify `https://<project-name>.pages.dev/app-ads.txt`.

## After deployment

Once your developer site is live and `/app-ads.txt` returns the AdMob line:

1. **Update Play Console "Developer contact: Website"**
   - Play Console → All apps → Aircast → Store presence → Main store listing → Contact details → Website
   - Paste your deployed URL (e.g. `https://aircast.netlify.app`)
   - Save changes
2. **Update Play Console "Privacy policy URL"**
   - Play Console → App content → Privacy policy
   - Change to `https://<your-domain>/aircast/privacy.html`
   - Save changes
3. **Wait 24 to 48 hours** for Play Console to push the website URL change to Google's app-ads.txt crawler.
4. **Trigger AdMob verification**
   - AdMob console → Apps → Aircast → "Check for updates" button on the app-ads.txt verification card
   - Verification usually completes within a few minutes once Play has synced

## Switching to Start.io (version 1.6)

The app uses Start.io from version 1.6. Deploy this folder on the day 1.6 goes live, not
before, because the privacy policy describes 1.6.

1. In the Start.io portal, open the app and copy its app-ads.txt lines.
2. Paste them into `app-ads.txt`, one per line. Remove the `google.com` line once the
   last version with AdMob is no longer in use.
3. Deploy, then check `https://getaircast.netlify.app/app-ads.txt` shows the new lines.

The AdMob steps above are kept only for history.

## Keeping it in sync

`aircast/privacy.html` is the only current privacy policy. When it changes, copy it over
`privacy_policy.html` in the repo root and redeploy. `docs/legal/privacy-policy.md` is outdated.
