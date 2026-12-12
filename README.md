# NotedAway

Plan your Minecraft projects as checklists. Write plans on your phone, then see and check them off inside Minecraft.

- **Sign in with Google** in the app.
- **Phone app**: an installable web app that works on Android, iPhone and PC and can be added to the home screen.
- **Minecraft**: a mod for Java Edition, for NeoForge (Minecraft 26.3) and Fabric (Minecraft 26.4). It runs only on your own game, so servers don't need it. Press <kbd>N</kbd> to see your plans, check things off, add steps and create plans. The plan you pick stays on screen while you play.
- **Light on traffic**: your edits are sent immediately. Changes from your other devices are fetched every 5 minutes, when you open the plans, or when you tap *Sync*. When nothing changed, the server answers with an empty response.
- Plans are personal: each account sees only its own plans.

| In Minecraft (<kbd>N</kbd>) | While you play | On your phone |
|---|---|---|
| ![Plans screen in Minecraft](docs/minecraft-plans.png) | ![Plan shown in the corner while playing](docs/minecraft-hud.png) | <img src="docs/app-phone.png" alt="NotedAway app on a phone" width="220"> |

```
phone / browser ──┐                        ┌── Minecraft (NeoForge or Fabric mod)
 (web app, PWA)   ├──► Cloudflare Worker ◄─┤
                  │     /api/*  + D1 (SQLite)
                  └── static files from web/
```

| Folder    | What it is |
|-----------|------------|
| `server/` | The API: a Cloudflare Worker with a D1 database. It checks Google sign-ins, stores plans and links Minecraft games. It also serves `web/`, which is built into the Worker on every deploy, so a deploy is a single upload. |
| `web/`    | The phone and desktop app: plain HTML, CSS and JS with no build step. Works offline and can be installed. |
| `mod/`    | The Minecraft mod (Java 25). Shared code is in `mod/common`; `mod/neoforge` (Minecraft 26.3) and `mod/fabric` (Minecraft 26.4) add each loader's entry point. |
| `tools/`  | `make_icons.py` redraws the pixel-art icon. |

## How linking Minecraft works

Minecraft accounts are not Google accounts, so the game is linked once with a code:

1. In Minecraft press <kbd>N</kbd> and choose **Get a link code**. The game shows a code like `K7MP-2QXA`.
2. On your phone open NotedAway, tap your account picture, choose **Link Minecraft** and type the code. You can also use **Open link** in game to do it in the PC's browser.
3. The game receives its own key. You can remove it any time under **Signed-in devices** in the app.

Only the game that asked for the code can collect the key, and codes expire after 10 minutes.

## Set it up

You need a free [Cloudflare](https://dash.cloudflare.com/sign-up) account, a Google Cloud project for sign-in, Node.js 20 or newer, and Java 25 for the mod.

### 1. Server and web app

```sh
cd server
npm install
npx wrangler login
npx wrangler d1 create notedaway      # copy the database_id it prints into wrangler.toml
npm run deploy                        # creates the tables and deploys
```

The deploy prints your address, for example `https://notedaway.<you>.workers.dev`.

### 2. Google sign-in

1. In [Google Cloud Console → APIs & Services → Credentials](https://console.cloud.google.com/apis/credentials), set up the OAuth consent screen. The basic scopes (email, profile) need no review.
2. Create an **OAuth client ID** of type **Web application**.
3. Under **Authorized JavaScript origins** add your Worker address, for example `https://notedaway.<you>.workers.dev`. Add `http://localhost:8787` if you also want to sign in locally.
4. Put the client ID in `server/wrangler.toml` under `[vars]` as `GOOGLE_CLIENT_ID`, then run `npm run deploy` again.

### 3. Phone

Open your Worker address on the phone and sign in. Then:
- **Android (Chrome)**: tap **Install** in the app bar, or use *Add to Home screen* from the menu.
- **iPhone (Safari)**: Share → *Add to Home Screen*.

To publish it on Google Play later, wrap the web app as a Trusted Web Activity with [Bubblewrap](https://github.com/GoogleChromeLabs/bubblewrap) or [PWABuilder](https://www.pwabuilder.com/). No app code changes are needed.

### 4. Minecraft mod

Ready-made files are in `downloads/`. They use https://notedaway.kextrerion.workers.dev as their server.

| Loader | Minecraft | File | Also needs |
|---|---|---|---|
| NeoForge | 26.3 | `downloads/notedaway-neoforge-26.3-1.0.0.jar` | nothing else |
| Fabric | 26.4 | `downloads/notedaway-fabric-26.4-1.0.0.jar` | [Fabric API](https://modrinth.com/mod/fabric-api) for 26.4 and Fabric Loader 0.20.1 or newer |

Put the file into your `.minecraft/mods` folder. In Prism Launcher, select the instance and choose **Edit → Mods → Add file**.

To use your own server, build the mod yourself:

1. Set your Worker address in `mod/gradle.properties` as `notedaway_default_server`. Players can also change it in game before linking.
2. Build both versions with Java 25:
   ```sh
   cd mod
   ./gradlew build
   ```
3. The files are in `mod/neoforge/build/libs/` and `mod/fabric/build/libs/`.

In game:

| Key / action | What it does |
|---|---|
| <kbd>N</kbd> | Open your plans (change it under Controls → NotedAway) |
| Click a step | Check it off, or uncheck it |
| Right-click a step | Edit its text |
| ✕ on a step | Delete it |
| **XYZ** | Add your current coordinates to the step you're typing |
| **Show on screen** | Keep this plan's open steps in the corner while you play |
| **Settings** | Show or hide the plan, choose top left or top right, choose how many steps to show, or unlink |

There is also an unbound key, *Show/hide plan on screen*, that you can assign in Controls.

Settings are stored in `.minecraft/config/notedaway.json`. Plans are cached in `notedaway-cache.json`, so they show up immediately and changes made offline are sent later.

## Develop

```sh
cd server
npm install
cp .dev.vars.example .dev.vars    # DEV_LOGIN=true: sign in with any email, localhost only
npm run dev                       # http://localhost:8787
```

Tests:

```sh
cd server
npm run typecheck
npm test                          # starts its own local Worker and database

# The mod against a real Minecraft (needs `npm run dev` running in another terminal):
cd mod
./gradlew :fabric:runClientGameTest -PclientGameTests   # Fabric, Minecraft 26.4
./gradlew :neoforge:runSmokeTest -PsmokeTest            # NeoForge, Minecraft 26.3
```

On a Linux machine without a screen or GPU, run the game tests like this. It needs the `xvfb` and `mesa-vulkan-drivers` packages:

```sh
VK_ICD_FILENAMES=/usr/share/vulkan/icd.d/lvp_icd.json \
JAVA_TOOL_OPTIONS="-Drenderpearl.vulkan.allowcpudevice=true" \
xvfb-run -a -s "-screen 0 1280x720x24" ./gradlew :fabric:runClientGameTest -PclientGameTests
```

For NeoForge, use the same line with `./gradlew :neoforge:runSmokeTest -PsmokeTest` at the end.

Both tests sign in as a "phone" through the API, link the game with a code and check a step off with the mouse. They then show the plan on screen, pull in a change made on the "phone", and unlink. The Fabric test also types a new step and opens the settings; the NeoForge test opens the screen with the <kbd>N</kbd> key. Screenshots are saved to `mod/fabric/build/run/clientGameTest/screenshots/` and `mod/neoforge/build/smoketest-run/screenshots/`.

### API in short

All routes are under `/api`. Signed-in requests send `Authorization: Bearer <token>`.

| Route | Purpose |
|---|---|
| `GET /config` | Google client ID and sync interval |
| `POST /auth/google` `{credential}` | Exchange a Google ID token for a session |
| `POST /auth/logout`, `GET /me`, `DELETE /sessions/:id` | Session and device management |
| `POST /link/start`, `POST /link/poll` | Used by the mod to get and collect a link code |
| `GET /link/info`, `POST /link/confirm` | Used by the app to confirm a code |
| `GET /sync?rev=N` | `204` if nothing changed since revision N, otherwise all plans |
| `POST /plans`, `PATCH/DELETE /plans/:id` | Plans |
| `POST /plans/:id/items`, `PATCH/DELETE /items/:id`, `POST /plans/:id/clear-done` | Steps |

Every change increases a per-account revision number. Clients remember the last one they saw, so a poll with no changes costs one tiny request.
