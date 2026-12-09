plugins {
    java
}

group = "dev.prisma"
version = "0.12.2"

// Paper 1.21.11 needs Java 21 at runtime, but you do NOT need JDK 21
// installed to compile: any JDK 21 or newer will do.
//
// We do NOT use a toolchain here. A toolchain would force Gradle to find
// exactly a JDK 21 on the machine and, if there is none, the build fails with
// "No matching toolchains found" even for those with a newer JDK.
// We use "release = 21" instead: your compiler, whatever it is, produces
// bytecode compatible with Java 21.
val javaRelease = 21

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(javaRelease)
}

// A clear message if someone tries to compile with a JDK that is too old,
// instead of javac's cryptic error.
gradle.taskGraph.whenReady {
    val current = JavaVersion.current()
    check(current.majorVersion.toInt() >= javaRelease) {
        "PrismaAC needs Java $javaRelease or newer to compile. " +
        "Java found: $current. Get a recent JDK from https://adoptium.net"
    }
}

repositories {
    mavenCentral()
    // Paper API
    maven("https://repo.papermc.io/repository/maven-public/")
    // PacketEvents
    maven("https://repo.codemc.io/repository/maven-releases/")
}

dependencies {
    // compileOnly: the server already provides these libraries at runtime, so
    // they must NOT go into the jar. If they did, the server would load a
    // second copy of PacketEvents and everything would break.
    // 0.12.1: the released jar is built against the OLDEST supported version (1.21.11, PacketEvents 2.12.1)
    // and runs on 26.x too. -Papi=26 compiles against Paper 26.3 and PacketEvents 2.14.0 (needs JDK 25) to
    // check that nothing the plugin uses is gone there.
    if (findProperty("api") == "26") {
        compileOnly("io.papermc.paper:paper-api:26.3.build.206-stable")
        compileOnly("com.github.retrooper:packetevents-spigot:2.14.0")
    } else {
        compileOnly("io.papermc.paper:paper-api:1.21.11-R0.1-SNAPSHOT")
        compileOnly("com.github.retrooper:packetevents-spigot:2.12.1")
    }
}

// -Papi=26: Gradle picks the dependency variants for the target Java version, and release 21 asks for Java 21 ones;
// paper-api 26.3 is published for Java 25 only and would not resolve. Without that matching it resolves, javac
// (JDK 25) reads its classes, and the plugin's bytecode stays at Java 21 (release above).
if (findProperty("api") == "26") {
    java {
        disableAutoTargetJvm()
    }
    gradle.taskGraph.whenReady {
        check(JavaVersion.current().majorVersion.toInt() >= 25) {
            "-Papi=26 compiles against Paper 26.3, whose classes need a JDK 25 or newer. " +
                    "Java found: ${JavaVersion.current()}"
        }
    }
}

// Replaces ${version} inside plugin.yml with the project's version.
// 0.12.1: the Paper 26.3 and PacketEvents 2.14.0 jars, only to check the plugin against them (sim.ApiCheck):
// they need Java 25, so they are fetched without compiling against them. ./gradlew api26Jars
val api26: Configuration by configurations.creating {
    isCanBeConsumed = false
    attributes { attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 25) }
}
dependencies {
    api26("io.papermc.paper:paper-api:26.3.build.206-stable")
    api26("com.github.retrooper:packetevents-spigot:2.14.0")
}
tasks.register<Copy>("api26Jars") {
    from(api26)
    into(layout.buildDirectory.dir("api26"))
}

tasks.processResources {
    val properties = mapOf("version" to project.version)
    inputs.properties(properties)
    filteringCharset = "UTF-8"
    filesMatching("plugin.yml") {
        expand(properties)
    }
}

tasks.jar {
    archiveFileName.set("PrismaAC-${project.version}.jar")
    // Apache 2.0 (section 4): the license and the NOTICE travel with every copy of the jar
    from(files("LICENSE", "NOTICE", "THIRD-PARTY.md")) {
        into("META-INF")
    }
}

// ---------------------------------------------------------------------------
// Test bench (NOT in the jar): a simulated vanilla client, a network with
// jitter and stalls, and the main-thread sampler running late as on a
// real server. It checks, without a server, that the movement checks do not
// accuse honest players and do catch the cheats.
//   ./gradlew banco         legit and cheat scenarios (table of results)
//   ./gradlew bancoUnita    targeted tests: scaffold, breaking, inventory...
//   ./gradlew bancoSpigot   the plugin also loads without Paper's classes
//   ./gradlew bancoHitbox   hitbox check: honest players with lag against enlarged hitboxes
//   ./gradlew bancoXray     anti-xray: what is hidden and what stays visible
//   ./gradlew bancoTrigger  triggerbot: humans against bots (v9.1)
//   ./gradlew bancoBacktrack backtrack: honest players against legacy and modern backtrack (v9.2)
//   ./gradlew bancoVelocity velocity, explosions, forced push and keepsprint (v9.4); jumpreset (0.12)
//   ./gradlew bancoMuro     velocity A: honest players pushed by a zombie against walls, slabs, stairs, fences; args: prima, VICINO, DEBUG
//   ./gradlew bancoFermo    velocity A: a still player who takes no knockback, how each knockback window ends; args: COMPLETO, PARZIALI, DEBUG
//   ./gradlew bancoWtap     a W-tap module that releases every movement key (generator written from a description of the module) and the three ideas on it; args: recordings (CSV files or folders), SESSIONI=N
//   ./gradlew bancoMace     mace: real falls against fake falls (v9.3)
//   ./gradlew bancoReach    reach B: honest players against reach 3.1-3.5, also the 1.8 client (v9.3)
//   ./gradlew bancoDepth    anti-xray: below the deepslate only fake stone, never air (v9.2)
//   ./gradlew bancoBanwave  banwave: queue, banwave.yml, ban commands (v9.3 staff)
//   ./gradlew bancoEsp      entity anti-ESP: sight as in Minecraft, no late pop-ins (v11 staff)
//   ./gradlew bancoAim      aim checks: simulated humans against aimbots
//   ./gradlew bancoSens     sensitivity solver (any slider)
//   ./gradlew bancoAura     killaura: humans against auras (reaction, snap and return) (0.11)
//   ./gradlew bancoArco     ballistic aim: bow humans (also those who lead the target) against ballistic aimbots (0.12.1)
//   ./gradlew bancoTraccia  replay of /prisma record CSVs through the real aim checks (0.12.1)
//   ./gradlew bancoForma    the speed shape of the combat turns, one-count steps, step over error, dead zone and reaction; simulated and real kept apart
//   ./gradlew bancoAssist   aim assist: yaw on the pitch step and early response, on recordings (0.12.1)
//   ./gradlew bancoCrystal  auto crystal and auto anchor: humans against auras and macros (0.12)
//   ./gradlew bancoCactus   anti cactus: vanilla client against a client that sees cactus as a full block (0.12)
//   ./gradlew bancoBot      invisible bot behind the player: humans against killaura (0.12)
//   ./gradlew bancoRounding rounding: humans' round pitches against cheats that round (0.12)
//   ./gradlew bancoAfk      anti-AFK macros: humans idle, now and then, rhythmic, digging, farming, fishing against exact, jittered, closed-loop macros
//   (tuning of the aim checks: java sim.AimTune flags|rnnrules|rnnwindows|targetrules|cluster|randomizer)
//   ./gradlew bancoStaff    logs, grouped alerts, stats, replay, zones, autoarmor, anti-crash (0.12)
//   ./gradlew bancoBaritone baritone: pathing bots against humans who explore, dig, build (0.12)
//   ./gradlew bancoLiquid   LiquidBounce: rotations within the tick, fixed god bridge, telly reset, superknockback, exact cooldown, blink/fakelag (0.12); the aim is in bancoAura (LB_*)
//   ./gradlew bancoScaffold scaffold: humans (bridges, pillars, telly) against Wurst, Meteor, Raven, LiquidBounce (0.12)
//   ./gradlew bancoPesca    AutoFish: humans (also those who time the fish) vs modules, -Ppesca="key=value;..."
//   ./gradlew bancoMira --args="<file or folder>"   aim recordings of the aimrec client mod
//   ./gradlew bancoBarca    boats: the bench boat against the vanilla 1.21.11 numbers, its laps against the boat engine, its rides through the boatphysics check
//   ./gradlew bancoCavallo  horses: the bench horse against the vanilla 1.21.11 numbers, its rides through the horsephysics check next to mountspeed
//   ./gradlew bancoMaiale   pigs: the bench pig and the carrot on a stick's boost against the vanilla 1.21.11 numbers, its rides through the pigphysics check
//   ./gradlew bancoStrider  striders: the bench strider warm and cold, on the lava floor and floating up, against the vanilla 1.21.11 numbers, its rides through the striderphysics check
//   ./gradlew bancoCarrello minecarts: VEHICLE_MOVE from a minecart (EntityControl, VehicleFly) caught by nosaddle, honest rides with exits, switches and teleports with no flag
//   ./gradlew bancoClick    autoclicker A-E: honest clicking (jitter, butterfly, drag, cooldown) vs clickers in ms, in ticks, on the cooldown tick, 1.21.11 and 1.21.1
//   ./gradlew bancoModello --args="<folder outside the repo>"   the bancoAura sessions written as recordings, for tools/train_model.py
//   ./gradlew bancoCarico --args="corto|completo|reale"   load: PrismaAC's cost per server tick with 10-100 players, main thread and packet threads
// After every change to the engine or to a movement check, run the bench again.
// ---------------------------------------------------------------------------
val banco: SourceSet = sourceSets.create("banco") {
    compileClasspath += sourceSets["main"].output + configurations["compileClasspath"]
    runtimeClasspath += output + compileClasspath
}

tasks.register<JavaExec>("banco") {
    group = "verification"
    description = "Legit and cheat movement scenarios against the prediction engine"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.Scenarios")
    args("3")
}

// 0.12.1: the exact engine (the client's physics redone tick by tick) against the faithful vanilla client
tasks.register<JavaExec>("bancoFisica") {
    group = "verification"
    description = "Exact engine: honest players with the vanilla 1.21.11 client and cheats just under the old maximums"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.PhysicsBench")
}

tasks.register<JavaExec>("bancoUnita") {
    group = "verification"
    description = "Targeted tests of scaffold, breaking, inventory, sprint, badpackets, elytra"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.Units")
}

// v8.1: loads and verifies every class of the plugin as on Spigot (Paper's
// classes are missing). If a class names Paper, the plugin would not start.
tasks.register<JavaExec>("bancoSpigot") {
    group = "verification"
    description = "Loads every class of the plugin without Paper's classes, as on Spigot"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.SpigotSim")
    args(sourceSets["main"].output.classesDirs.first().absolutePath)
}

// v9: hitbox (honest hits with lag against enlarged hitboxes) and anti-xray
// (hiding rules, fake ores, encoding of the rewritten chunks).
tasks.register<JavaExec>("bancoHitbox") {
    group = "verification"
    description = "Honest hits and enlarged hitboxes with network, transactions and client interpolation"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.HitboxSim")
    args("0.08", "0.03")
}

tasks.register<JavaExec>("bancoXray") {
    group = "verification"
    description = "Anti-xray on a chunk's data: what is hidden, what stays, fake ores"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.XraySim")
}

// v8.2: the triggerbot against humans (reactive, anticipating, champion
// reflexes, spam clicking without cooldown) and triggerbots, with network and client
// simulated to the millisecond. About a minute.
// v9.3: velocity (A, B, C, D) and keepsprint against the antiknockbacks of Raven,
// LiquidBounce and Meteor; mace with the fake fall (Wurst, Meteor); reach B.
tasks.register<JavaExec>("bancoVelocity") {
    group = "verification"
    description = "Velocity check (also explosions and forced push), keepsprint and jumpreset: honest players against antiknockback"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.VelocitySim")
}

tasks.register<JavaExec>("bancoMuro") {
    group = "verification"
    description = "Velocity A against a wall: honest players pushed by a zombie against walls, slabs, stairs, fences"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.VelocityWallSim")
}

tasks.register<JavaExec>("bancoFermo") {
    group = "verification"
    description = "Velocity A standing still: a still player who cancels the knockback, how each knockback window closes"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.VelocityStillSim")
}

tasks.register<JavaExec>("bancoWtap") {
    group = "verification"
    description = "W-tap that releases every movement key: generator written from a description of the module, real recordings, ideas 1-3"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.WTapSim")
}

tasks.register<JavaExec>("bancoMace") {
    group = "verification"
    description = "Mace check: real falls (ledges, wind charge, elytra) against fake falls"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.MaceSim")
}

tasks.register<JavaExec>("bancoReach") {
    group = "verification"
    description = "Reach B: honest players against reach 3.1-3.5 (Raven), 1.21 and 1.8 clients"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.ReachSim")
    // -PreachArgs="-Dreach.extra=true": smart reach and enlarged hitboxes (with -Dreach.old=true: 1.21.1)
    (project.findProperty("reachArgs") as String?)?.let { jvmArgs(it.split(" ")) }
}

// v9.3 staff: the banwave queue (duplicates, file, which commands are bans).
// v11 staff: entity anti-ESP as in Minecraft (range, shapes, F5, late pop-ins).
tasks.register<JavaExec>("bancoEsp") {
    group = "verification"
    description = "Entity anti-ESP: what stops the sight, range against a dense crowd, simulated matches"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.EspSim")
}

tasks.register<JavaExec>("bancoBanwave") {
    group = "verification"
    description = "Banwave: queue without duplicates, banwave.yml, ban commands of the ladder"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.BanwaveSim")
}

// v9.2: "below the deepslate you cannot see" (DepthMask): floor and filling.
tasks.register<JavaExec>("bancoDepth") {
    group = "verification"
    description = "Anti-xray by depth: below the floor only fake stone and ores, never air"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.DepthSim")
}

// v9.2: legacy and modern backtrack against honest players with lag, low FPS and jitter.
tasks.register<JavaExec>("bancoBacktrack") {
    group = "verification"
    description = "Backtrack check: honest players (lag, low FPS, jitter) against legacy and modern backtrack"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.BacktrackSim")
}

tasks.register<JavaExec>("bancoTrigger") {
    group = "verification"
    description = "Triggerbot check: humans against triggerbots, simulated network and interpolation"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.TriggerSim")
    // -PtriggerArgs="-Dtrigger.ray=tutti": a triggerbot written from a description of the module (fermo, corre, vicino or tutti)
    (project.findProperty("triggerArgs") as String?)?.let { jvmArgs(it.split(" ")) }
}

// v10: aim checks (a simulated human with a real mouse against 6 kinds of aimbot,
// 400 human rotations before the cheat) and the sensitivity solver
// (slider at 1/142, GUI x2/x3, arrows, options.txt; from 40 to 1000 fps).
tasks.register<JavaExec>("bancoAim") {
    group = "verification"
    description = "Aim checks: simulated humans (no report) against aimbots"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.AimSim")
    args("100", "3000", "-", "400")
}

tasks.register<JavaExec>("bancoSens") {
    group = "verification"
    description = "Sensitivity solver: the quantum is locked and nothing breaks for honest players"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.SensSim")
    args("60", "3000")
}

tasks.register<JavaExec>("bancoAura") {
    group = "verification"
    description = "Killaura (0.11): humans against auras, reaction and killaura checks (snap and return)"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.AuraSim")
    args("20", "120")
    // 0.12.1: -PauraArgs="-Daura.vscale=0.5 -Daura.range=8" to try other targets without touching the defaults
    (project.findProperty("auraArgs") as String?)?.let { jvmArgs(it.split(" ")) }
}

// the rotations of the bancoAura sessions (cheat_banco-*, banco-umano_*) written as /prisma record CSVs
// for tools/train_model.py. ./gradlew bancoModello --args="C:/path/folder [seconds] [sessions]"
tasks.register<JavaExec>("bancoModello") {
    group = "verification"
    description = "Model check data: bench humans and cheats as recordings for tools/train_model.py"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.ModelData")
}

tasks.register<JavaExec>("bancoArco") {
    group = "verification"
    description = "Ballistic aim (0.12.1): bow humans against ballistic aimbots, check projectileaim"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.ArcoSim")
    args("10", "120")
}

// 0.12.1: replay of real recordings (/prisma record) through the real aim checks.
// ./gradlew bancoTraccia --args="C:\path\a.csv C:\path\b.csv" (without arguments: the CSVs in Downloads)
tasks.register<JavaExec>("bancoTraccia") {
    group = "verification"
    description = "Real recordings: which aim checks would fire (scaffold gate on and off)"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.Traccia")
    // -PtracciaArgs="-Ddet.pitch=0.40" turns on determinism's pitch rule (off in the factory config)
    (project.findProperty("tracciaArgs") as String?)?.let { jvmArgs(it.split(" ")) }
}

// bench only: the speed shape of the combat turns of three ticks or more, and the aim generators'
// ideas 2-5, on the bancoAura sessions and on real recordings (kept apart).
// ./gradlew bancoForma --args="semi=20 secondi=120 profili=HUMAN,MOTOR C:/path/records" (senza=sim|veri,
// turni=<file.csv>); -PformaArgs="-Daura.stops=0.3 -Dmotor.micro=0.1" for other targets and generator values
tasks.register<JavaExec>("bancoForma") {
    group = "verification"
    description = "Aim generators: turn shape and aim generator measures, simulated and real recordings apart"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.TurnShape")
    (project.findProperty("formaArgs") as String?)?.let { jvmArgs(it.split(" ")) }
}

// 0.12.1: aim assist lab on /prisma record recordings (yaw on the pitch step, early response to target
// reversals). ./gradlew bancoAssist --args="a.csv b.csv"
tasks.register<JavaExec>("bancoAssist") {
    group = "verification"
    description = "Aim assist: candidate statistics on real and bot recordings"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.AssistLab")
}

// 0.12: auto crystal and auto anchor. Faithful 1.21.11 client (frame, tick,
// packet order), real network and PING/PONG; humans against Argon, Meteor,
// ThunderHack; a mini-suite of sequences per letter.
// Arguments: sessions per profile and network, seconds per session.
tasks.register<JavaExec>("bancoCactus") {
    group = "verification"
    description = "Anti cactus (0.12): vanilla client against a client that sees cactus as a full block"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.CactusSim")
    args("60")
}

// 0.12: rounding check (rounded rotations): vanilla client in float,
// round pitch after a teleport, pillar at 90, sensitivity 0% and 200%,
// against cheats that round to 1 or 2 decimals; the old check and the current one.
// Arguments: players per scenario, rotations per player.
// lure test: an invisible decoy in front of the crosshair, humans vs LiquidBounce Aimbot (soft, default, linear)
tasks.register<JavaExec>("bancoLure") {
    group = "verification"
    description = "Lure test: humans who cannot see the decoy vs aim assists that follow it"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.LureSim")
}

// AutoFish. Server ticks, network both ways, client frames and ticks; humans (reacting, trained, timing the
// fish) vs modules (first tick, fixed and random delays), also slow server, low FPS and clients before 1.21.2.
// ./gradlew bancoPesca -Ppesca="sameNeed=15;sameNeed=16" runs once per set of checks.autofish values (';' between sets),
// -PpescaArgs="60 600" = players per kind and network, bites per player (default 30 150)
tasks.register<JavaExec>("bancoPesca") {
    group = "verification"
    description = "AutoFish: humans vs modules that pull the rod as soon as a fish bites"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.PescaSim")
    args(((project.findProperty("pescaArgs") as String?) ?: "30 150").trim().split(" "))
    (project.findProperty("pesca") as String?)?.let { systemProperty("pesca.set", it) }
}

// autoclicker A-E through the real check and tick clocks. -PclickArgs="sessions seconds" (default 20 120),
// -Pclick="key=value,...;..." one run per set of checks.autoclicker values, -PclickOnly="JITTER,DELAY" some profiles,
// -PclickRec="<file or folder>" also replays the presses of aimrec recordings.
// -PclickProbe=true prints the gaps between the client's click ticks; -PclickOnly=ZEROSUM runs the zero-sum clickers.
tasks.register<JavaExec>("bancoClick") {
    group = "verification"
    description = "AutoClicker: honest clicking vs clickers, tests A-E on 1.21.11 and 1.21.1"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.ClickSim")
    args(((project.findProperty("clickArgs") as String?) ?: "20 120").trim().split(" "))
    (project.findProperty("click") as String?)?.let { systemProperty("click.set", it) }
    (project.findProperty("clickOnly") as String?)?.let { systemProperty("click.only", it) }
    (project.findProperty("clickRec") as String?)?.let { systemProperty("click.rec", it) }
    (project.findProperty("clickProbe") as String?)?.let { systemProperty("click.probe", it) }
    (project.findProperty("clickRates") as String?)?.let { systemProperty("click.rates", "true") }
}

// aim recordings of the aimrec client mod (aimrec/): reaction, overshoot, flicks, tracking, clicks, jitter.
// ./gradlew bancoMira --args="<file or folder>"; --args="--esempio build/aim-esempio.csv.gz" writes a synthetic file.
tasks.register<JavaExec>("bancoMira") {
    group = "verification"
    description = "Aim recordings: reaction, overshoot, flicks, tracking, clicks and jitter per file"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.MiraSim")
}

tasks.register<JavaExec>("bancoBarca") {
    group = "verification"
    description = "Boats: the bench boat against the vanilla 1.21.11 numbers, its laps against the boat engine, its rides through the boatphysics check; --args=\"file.csv\" replays the #VEHICLE rows of a recording"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.BoatBench")
}

tasks.register<JavaExec>("bancoCavallo") {
    group = "verification"
    description = "Horses: the bench horse against the vanilla 1.21.11 numbers, its rides through the horsephysics check next to mountspeed"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.HorseBench")
}

tasks.register<JavaExec>("bancoMaiale") {
    group = "verification"
    description = "Pigs: the bench pig against the vanilla 1.21.11 numbers, its rides (boosts, a boost only the client holds, cheats) through the pigphysics check"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.PigBench")
}

tasks.register<JavaExec>("bancoStrider") {
    group = "verification"
    description = "Striders: the bench strider against the vanilla 1.21.11 numbers (warm and cold, lava floor, floating), its rides on lava and land through the striderphysics check"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.StriderBench")
}

tasks.register<JavaExec>("bancoCarrello") {
    group = "verification"
    description = "Minecarts: VEHICLE_MOVE from a minecart (EntityControl, VehicleFly) caught by nosaddle; honest rides up and down hills, shift exits, minecart to boat to minecart and teleports with no flag"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.MinecartBench")
}

// the load bench, measures only (ms per tick on the main thread and summed on the packet threads, JFR per check)
tasks.register<JavaExec>("bancoCarico") {
    group = "verification"
    description = "Load: PrismaAC's cost per server tick with 10-100 simulated players, factory and all-on config, JFR ranking of the checks"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.LoadBench")
    jvmArgs("-XX:FlightRecorderOptions:stackdepth=256")
    // -PcaricoArgs="-Dload.secs=60 -Dload.players=50" to change the length or the player counts
    (project.findProperty("caricoArgs") as String?)?.let { jvmArgs(it.split(" ")) }
}

// 0.12.1: cinematic camera: humans through the smooth camera vs smoothing aimbots (what the detector exempts)
tasks.register<JavaExec>("bancoCinematic") {
    group = "verification"
    description = "Cinematic camera: humans through the smooth camera vs aimbots that try to pass for it"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.CinematicSim")
}

tasks.register<JavaExec>("bancoRounding") {
    group = "verification"
    description = "Rounding (0.12): humans with round pitches against cheats that round the rotation"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.RoundingSim")
    args("200", "3000")
}

// anti-AFK macros (repeated movements, not being AFK), with the check's own detector. Arguments: human
// sessions per profile, macro sessions per profile, minutes per session, keys known (1 = PLAYER_INPUT, 0 = movement only).
tasks.register<JavaExec>("bancoAfk") {
    group = "verification"
    description = "Anti-AFK macros: humans away, idle, rhythmic, digging, farming, fishing vs exact, jittered and closed-loop macros"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.AfkSim")
    args("40", "20", "30", "1")
}

// 0.12: the invisible bot behind the player (aurabot test, /bot check). Vanilla
// client with network and interpolation against auras with no rotations, silent,
// switch, smooth, with a field of view. Argument: tests per scenario and network.
tasks.register<JavaExec>("bancoBot") {
    group = "verification"
    description = "Aura bot (0.12): humans (duel, surrounded, spinning) against auras that hit the invisible bot"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.BotSim")
    args("300")
}

tasks.register<JavaExec>("bancoCrystal") {
    group = "verification"
    description = "Auto crystal and auto anchor (0.12): humans against crystal and anchor auras"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.CrystalSim")
    args("24", "150")
}

// 0.12: Baritone (new, old, without jitter, walking only) against humans
// who explore, dig, build, and the worst cases of every signal.
// Arguments: sessions per profile, seconds per session.
tasks.register<JavaExec>("bancoBaritone") {
    group = "verification"
    description = "Baritone check (0.12): simulated Baritone against simulated humans"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.BaritoneSim")
    args("30", "180")
}

// 0.12: LiquidBounce. multirotation (targeted tests) and godbridge (simulated
// sessions); the aim (lockpoint) is in the killaura bench: the LB_* profiles
// of bancoAura (./gradlew bancoAura --args="8 120 LB").
tasks.register<JavaExec>("bancoLiquid") {
    group = "verification"
    description = "Checks against LiquidBounce (0.12): multirotation, godbridge and superknockback"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.LiquidSim")
    args("100")
}

// 0.12 staff: grouped alerts and filters, exemptions and zones, flag history,
// statistics and false positives, replay, autoarmor check, packet limiter.
tasks.register<JavaExec>("bancoStaff") {
    group = "verification"
    description = "Staff tools (0.12): logs, stats, replay, zones, autoarmor, anti-crash"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.StaffSim")
}

// 0.12: scaffold (M, N, Q, R and the packet order J, K, L, O, P): humans
// who build, bridge while sneaking, pillar and telly bridge against
// the scaffolds of Wurst, Meteor, Raven, LiquidBounce and an injected client.
// Arguments: sessions per profile, seconds per session.
tasks.register<JavaExec>("bancoScaffold") {
    group = "verification"
    description = "Scaffold check (0.12): cheat scaffolds against simulated humans"
    classpath = banco.runtimeClasspath
    mainClass.set("sim.ScaffoldSim")
    args("20", "60")
}

// Convenience: ./gradlew deploy copies the jar into the test server.
tasks.register<Copy>("deploy") {
    dependsOn(tasks.jar)
    from(tasks.jar)
    into(layout.projectDirectory.dir("run/plugins"))
}

// 0.12.1: -Pmob reruns the combat benches (bancoAura, bancoTrigger, bancoBacktrack, bancoReach)
// with the target as a MOB instead of a player: the checks must work the same.
tasks.withType<JavaExec>().configureEach {
    if (project.hasProperty("mob")) {
        systemProperty("sim.mob", "true")
    }
}
