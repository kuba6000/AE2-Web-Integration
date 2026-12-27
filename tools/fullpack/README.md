# Full modpack launchers

Run a pinned full modpack with the production mod built from this checkout. Requires Python3.10+
on `PATH` and the normal Java25/Node build prerequisites. Dedicated-server tasks ask once for
Minecraft EULA acceptance.
Gradle selects the game's Java runtime through its toolchains; Python launcher dependencies are
installed automatically in a local virtual environment.

From the repository root:

Linux (Bash):

```bash
./gradlew :forge-1.7.10:runFullPack
./gradlew :forge-1.7.10:runFullServer
```

Windows (PowerShell):

```powershell
.\gradlew.bat :forge-1.7.10:runFullPack
.\gradlew.bat :forge-1.7.10:runFullServer
```

Linux needs Python's virtual-environment and `ensurepip` support. On Debian/Ubuntu, install
`python3-venv` alongside Python3.10+ before the first launch. The client needs a graphical session
and working OpenGL drivers; the dedicated server can run without a desktop.

Replace `forge-1.7.10` with `forge-1.12.2`, `forge-1.20.1`, or
`neoforge-1.21.1`. The default packs are GTNH Daily824 (2026-11-08), Nomi-CEu1.7.7, Monifactory0.13.8 and ATM10 8.5,
respectively. Exact versions, files and hashes are recorded under `profiles/`. Normal launches do
not update these pins. Deleted or unavailable pinned downloads stop preparation with an error.

`runFullPack` builds and installs both the main mod and standalone icon generator, then opens the
client menu. `runFullServer` installs only the main mod and starts a dedicated server. Use
`prepareFullPack` or `prepareFullServer` to prepare without starting Minecraft. A supplied client
world appears in Singleplayer; select it there. No automated test suite is run by these commands.

## Dedicated-server QA

`testFullServer` runs the production mod in the pinned modpack with zero players. The first run
creates a world, checks the controllers, stock, patterns and CPUs through the HTTP API, stops
the server cleanly and saves a reusable ZIP. Every test starts from a separate restored copy.
No client, icon exporter, player account or pre-existing save is needed.

Run one pack or all four in sequence. Use `gradlew.bat` on Windows. The packs share the default
ports, so use one worker for the matrix. `--continue` lets the remaining adapters run after a failure.

```bash
./gradlew :forge-1.20.1:testFullServer
./gradlew --max-workers=1 --continue :forge-1.7.10:testFullServer :forge-1.12.2:testFullServer :forge-1.20.1:testFullServer :neoforge-1.21.1:testFullServer
```

The world has three disconnected networks on a 15 by 15 platform. Offsets are relative to the
assembly controller. All machines stay in the same chunk.

| Network | Position | CPU | Scenario |
| --- | --- | --- | --- |
| Assembly | Center | Assembly 1k | A molecular assembler uses one log for two GTNH or four Nomi planks. Modern packs use four clay balls for one clay block. |
| Processing | Z +5 | Forge 4k and Forge 16k | Smelter feeds a coal furnace. A hopper and interface return stone. Hold sends iron to a chest with no output to exercise pause and cancellation. A second synthetic pattern requests absent gold. |
| Fluids | Z −5 | Hydro 16k | Two Ender IO tanks fill water and lava buckets. GTNH and modern packs consume 1,000 mB per pattern. Nomi sends empty buckets to prefilled tanks and leaves the ME fluid cell unchanged. |

GTNH uses a Witchery poppet shelf to keep the spawn chunk ticking. Nomi uses the AE2WTLib
controller ticket in the generated world and enables the corresponding pack option on restore.
Modern packs use `forceload`. Monifactory uses a higher flat surface for Lost Cities spawn checks.

The suite uses a random admin password with local bypass disabled. It checks settings revisions,
themes, pin lifecycle and groups when available, stock and crafting history, missing inputs, plan
trees, CPU selection by ID, two concurrent item streams, CPU events and cancellation. Pause is
capability-dependent. Offline registration, skipping an invalid update tag and absent icon pages
exercise rejection paths. Successful player registration and client icon generation need separate
coverage. The HTTP listener uses the mod's normal bind address. Run on a trusted host.

For a JAR with device flow tracking, use `-PfullpackDeviceFlow=true` with `testFullServer` to
include the device scenario. Use `-PfullpackDeviceFlow=only` to run it with fixture validation
alone on any of the four modpacks. It validates the restored networks, enables 60-second flow history on Hydro
and feeds one iron ingot through the water station's ME interface and two through the lava station's.
The launcher waits for a live Flow observation before placing the hoppers. GTNH and Nomi-CEu
must report two different interfaces called Return. On 1.20.1 and 1.21.1 the launcher also feeds
four ingots through a named Intake Pattern Provider. A west-facing ME Export Bus on Hydro
exports three apples into a chest. The test waits up to 150 seconds for saved history and checks
the device positions, part side, quantities and operation counts against the network totals at
one window end. It queries the assembly network with the apple key and the Hydro bus ID to check
that both lists stay empty there. It also checks the archived device list against the live response
and expects HTTP 409 when using the bus as a cursor on the other network.
The `deviceFlow` entry in `result.json` records the iron deliveries and the
`export` entry within it records the apples. All changes affect only the restored copy.
Use `--device-flow` to include these checks in the regular suite. Both flags default to off.

After preparing Monifactory, set `GAME_JAVA` to the game Java executable and `MOD_JAR` to the
tracking build. Use the existing fullpack home and profile to reuse its fixture.

```bash
home=.gradle/fullpack
profile=monifactory-0.13.8
"$home/python/bin/python" tools/fullpack/run_fullpack.py test --device-flow-only \
  --role server --profile "$profile" --lock "tools/fullpack/profiles/$profile/server.lock.json" \
  --cache "$home/objects" --runtime-cache "$home/minecraft" --runtime-root "$home/runtimes" \
  --java "$GAME_JAVA" --mod-jar "$MOD_JAR" --memory-mib 4096 --server-timeout 600 --stop-timeout 120
```

For a JAR that includes Standing Orders, add `-PfullpackStandingOrders=true`. The suite orders a
batch, checks that a refresh does not duplicate it, restarts the server with the same database,
checks the stock again and raises the target. It requires another automatic batch before deleting
the order and submitting a manual craft. On the furnace grid a second scenario supplies a missing
gold ingot via a hopper and waits for an automatic retry. An intentionally stalled processing
pattern occupies the 4k CPU while a stone order waits for that exact CPU, even though a second
CPU with the same name is idle. After a restart, the test cancels the stalled job and checks
the queued smelt, stock and order attribution in history.

ATM10 also places an Advanced AE Quantum Core above the processing grid's energy cell in the
restored copy. Two jobs share its free capacity while both Forge CPUs remain available. The test
pauses, resumes and cancels the stalled job over HTTP, observes its events and checks that the
other job returns exactly one stone. Both virtual CPU keys must retire and the original slot
must regain all 256 MiB. The default run submits both jobs through the web API.

With `-PfullpackStandingOrders=true`, the first virtual CPU must survive the existing restart.
Submitting a plan to that busy key must fail. The stone order selects the free slot, reports its
own executing CPU and returns to idle after one smelt. A new job on the released slot provides
cancellation history since tracking data is held in memory across the lifetime of a server.
The `advancedAE` section of `result.json` includes CPU keys, capacity, requester, provider and
the tracked cancellation. A nonzero `cancelledDiamond.craftedTotal` produces a warning because
the Hold chest cannot produce a diamond. Actual diamond stock must remain zero.

To test production JARs from another checkout, supply `-PfullpackModJar`. The optional `{adapter}` placeholder expands
to the Gradle project name.

```bash
./gradlew :forge-1.20.1:testFullServer -PfullpackStandingOrders=true \
  '-PfullpackModJar=/path/to/builds/{adapter}/build/libs/ae2webintegration-VERSION.jar'
```

To check a multistage order on stock AE2 15.4.10 with GuideME, run the server-only profile below
with a Standing Orders build. It creates a fresh furnace and two assemblers, checks every edge
in the six-slab plan and discards that preview. The automatic job must leave one spare stone
brick and six slabs. The report includes the plan, tree, inventory and history with the order
key, provider locations, quantities and timings. This profile needs no saved world or extra mods.

```bash
./gradlew :forge-1.20.1:testFullServer '-PfullpackProfile=stock-ae2-1.20.1' \
  -PfullpackStandingOrders=true -PfullpackModJar=/path/to/standing-orders.jar
```

Archives live at `<fullpackHome>/fixtures/qa-test-<slot>/network-v2-<lock hash>.zip`.
The generated archive excludes the web database and session lock. Use a new `fullpackSlot` to
build a separate baseline. Results, JUnit XML and the logs for each server start are under
`<fullpackHome>/runtimes/<slot>/test/` in `result.json`, `TEST-fullpack.xml` and
`builder.log`, `test.log` or `restart.log`. The JSON includes hashes and the HTTP operations
observed. Keep raw logs and instance credentials private.

`surveyFullServer` requires an explicit world folder or ZIP. It boots a copy in its own
`runtimes/<slot>/survey/` instance, disables standing orders and reports loaded grids, CPU activity,
resource counts and craftable types. It sends no construction or crafting requests. Normal world
ticks can change the copy. A remote base needs working offline chunk loading. A survey with no
online grid times out. Both QA tasks ignore the manual launcher's implicit `.worlds` archive.

```bash
./gradlew :neoforge-1.21.1:surveyFullServer -PfullpackWorld=/path/to/world.zip
```

## Local instances and settings

Missing modpack files, configuration, scripts, Minecraft assets and loader libraries are downloaded
and cached. Every prepare/run replaces its own client or server game directory with a fresh copy.
Preparation prints its current stage, file/byte progress and elapsed activity during longer waits.
Loader installation keeps detailed output in the runtime cache's `installation.log` and reports
progress to the console. Gradle's task percentage is separate from download or installation progress.
The source world and download cache are retained. Client and server use separate owned directories;
a second process cannot reset an instance that is already running. These instances are independent
of Prism Launcher and personal account tokens.

Clients start muted under the offline name `FullpackTest`. Servers bind the game port to localhost,
disable whitelist enforcement and use offline mode. The HTTP API has a generated administrator
password. Manual instances allow password-free access over loopback. Automated tests and surveys
require authentication on all interfaces. The HTTP listener binds all interfaces and defaults
to port 23240 on the server or 23241 in the client's local world. Find its password in the instance's
`config/ae2webintegration/config.toml`. Our telemetry and update checker are disabled.

The default cache is `<checkout>/.gradle/fullpack`; prepared games are under
`runtimes/<slot>/<client|server|test|survey>/game`. Each has its own lock and ownership marker.
`stop` in the manual server console saves and shuts down the game.
Ctrl+C requests shutdown before enforcing the process deadline.

The first server preparation or launch asks for EULA acceptance. The answer is saved as
`eula=true` in `<fullpackHome>/eula.txt`, shared by all profiles and retained when instances reset.
Each prepared server receives its own `eula.txt`. For noninteractive use, accept once with
`-PfullpackAcceptEula=true` or `FULLPACK_ACCEPT_EULA=true`; later commands need no acceptance flag.
The Python CLI stores the same file beside its `--runtime-root` directory and accepts
`--accept-eula` for noninteractive use.

When sharing a checkout between Windows and Linux/WSL, use a separate `fullpackHome` for each
system, for example `-PfullpackHome="$HOME/.cache/ae2wi-fullpack"` in Bash. Installed Python/game
runtimes and saved launch commands contain platform-specific paths.

| Gradle property | Meaning |
| --- | --- |
| `fullpackHome` | Cache, Python environment and owned instances; default `.gradle/fullpack` |
| `fullpackProfile` | Profile directory name under `tools/fullpack/profiles` |
| `fullpackSlot` | Instance name; defaults to the selected profile |
| `fullpackWorld` | Use this world directory or ZIP for this run. It must contain `level.dat` at its root. |
| `fullpackJava` | Explicit game Java executable instead of Gradle's toolchain selection |
| `fullpackPython` | Python3.10+ executable used to create the launcher environment |
| `fullpackMemoryMiB` | Heap limit; default6144 for clients and4096 for servers |
| `fullpackPort` | Game server port; default25585 |
| `fullpackWebPort` | HTTP port; default23240 server /23241 client |
| `fullpackModJar` | Production JAR override for test or survey, relative to the repository or absolute |
| `fullpackStandingOrders` | Include automatic crafting and restart checks in test, default false |
| `fullpackServerTimeout` | QA startup timeout for each server launch in seconds, default 600 |
| `fullpackUser` | Offline client name; default `FullpackTest` |
| `fullpackJoinServer` | Optional localhost address for modern/1.12.2 multiplayer startup |

By default both manual roles restore `.worlds/<fullpackProfile>.zip` from the checkout, when present.
This directory is local and ignored by Git. Profiles without an archive use the pack's normal startup.
For example, `.worlds/atm10-8.5.zip` supplies the same starting world for every ATM10 slot.
Relative paths are resolved from the repository root. Client tasks do not require EULA acceptance.
GTNH connects through Multiplayer → Direct Connect after the menu
loads; its Forge startup-join path is unsupported by these Gradle tasks.

Restart a prepared instance without resetting its world or settings:

Linux:

```bash
.gradle/fullpack/python/bin/python tools/fullpack/run_fullpack.py execute --runtime-root .gradle/fullpack/runtimes --profile monifactory-0.13.8 --role server
```

Windows:

```powershell
.gradle/fullpack/python/Scripts/python.exe tools/fullpack/run_fullpack.py execute --runtime-root .gradle/fullpack/runtimes --profile monifactory-0.13.8 --role server
```

Direct CLI `prepare`/`run` also accepts locked
content, runtime, JAR and world paths; use `--help` for arguments.

Run the launcher tests without starting Minecraft:

Linux:

```bash
.gradle/fullpack/python/bin/python -m unittest discover -s tools/fullpack -p 'test_*.py'
```

Windows:

```powershell
.gradle/fullpack/python/Scripts/python.exe -m unittest discover -s tools/fullpack -p "test_*.py"
```
