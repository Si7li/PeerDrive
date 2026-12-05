# PeerDrive

**Distributed file sharing and synchronization in pure Java**, built for the distributed systems course at ENICAR.

PeerDrive has two parts:

| | What it is | Concepts |
|---|---|---|
| **Part 1** | A thread-based **simulator** of N processes exchanging messages | Lamport clocks, Mattern vector clocks, causality, Ricart–Agrawala mutual exclusion |
| **Part 2** | A **hybrid client/server–P2P** file sharing app over TCP sockets | Tracker elected by the bully algorithm, per-file Ricart–Agrawala locks, version vectors, chunked parallel downloads, multicast discovery |

No frameworks and no runtime dependencies: only the JDK (`java.net`, `java.util.concurrent`), Maven and JUnit 5.

> **Status:** Part 1 (M1.0–M1.7) and Part 2 (M2.1–M2.9) are done, including the GUI, and covered by 100+ unit, stress and integration tests. Not done: the optional UDP heartbeats (M2.7b).

---

## Features

**Part 1: simulator**
- N processes, each in its own thread, over a simulated network with random delays (channels are **not** FIFO).
- Every event is dated with a **Lamport clock** `(i, H)` and a **vector clock** `{1:2, 2:3, 3:1}`, printed in the course notation (`e23` = 3rd event of P2).
- End-of-run analysis: total order, clock condition check, examples of `e -> e'` and `e || e'`, and pairs that show **Lamport's limitation** (`H(e) < H(e')` yet `e || e'`).
- **Ricart–Agrawala** mutual exclusion with checks for safety (never two processes in the critical section), liveness (every request served) and message count (2(N−1) per entry).
- Reproducible runs with `--seed`.

**Part 2: peer-to-peer file sharing**
- **Tracker** (membership + catalog), elected with the **bully algorithm**: kill it and the peer with the highest id takes over within seconds.
- **Per-file distributed locks** with Ricart–Agrawala (the same class as Part 1, now over sockets).
- **Versioned files** (version vectors) with subscriptions: subscribers download new versions automatically.
- **Chunked parallel downloads** from every peer that holds the file, with SHA-256 checks per chunk.
- **Multicast discovery** of the tracker (`239.255.42.42:4446`), or `--join host:port` of any peer.
- Crash detection with heartbeats; a text-line protocol you can read in the logs.

**GUI (Swing, part of the JDK)**
- **Chronogram** of a simulation, drawn live: one line per process, messages as arrows, waiting periods and critical sections as coloured bands. Click an event to colour its causal past (blue) and future (red) from the vector clocks. Export to PNG for the report.
- **Peer window:** members with the tracker highlighted, the catalog, lock / edit / release buttons with the waiting state, a progress bar per download split by source peer, election status, the clocks and a live log. A **Crash** button stops the peer without saying goodbye.

![Chronogram of a run with N=3: event e3.11 selected, its causal past in blue and future in red](docs/chronogram.png)

![Peer B waiting for the lock held by A, while the log shows its REQUEST and the REPLYs](docs/peer-waiting.png)

## Architecture (Part 2)

```mermaid
flowchart LR
    subgraph Peers
        A["Peer A<br/>(tracker)"]
        B[Peer B]
        C[Peer C]
        D[Peer D]
    end
    B -- "REGISTER / HEARTBEAT / SHARE" --> A
    C -- "REGISTER / HEARTBEAT / SHARE" --> A
    D -- "REGISTER / HEARTBEAT / SHARE" --> A
    B <-. "REQUEST / REPLY (locks)<br/>GET_CHUNK / CHUNK" .-> C
    C <-. "P2P" .-> D
    B <-. "P2P" .-> D
```

- **Client/server:** each peer registers with the tracker and sends it heartbeats. The tracker keeps the members, the catalog and the subscriptions, and pushes changes (`PEER_JOINED`, `PEER_LEFT`, `UPDATE`).
- **Peer-to-peer:** locks (`REQUEST`/`REPLY`) and file chunks go directly between peers. The tracker is not involved.
- Any peer can become the tracker: they all run the same code.

## Quick start

**Requirements:** JDK 21 or newer. Maven doesn't need to be installed: the wrapper (`./mvnw`) downloads it.

```bash
git clone https://github.com/Si7li/PeerDrive.git
cd PeerDrive
./mvnw package          # compile + run the tests + build the jar   (Windows: mvnw.cmd package)
```

`./mvnw -q package -DskipTests` builds without the tests (they take about a minute).

### Run the simulator (Part 1)

```bash
java -cp target/classes peerdrive.sim.SimulatorMain --n 3 --events 10 --cs-requests 2 --seed 42
java -cp target/classes peerdrive.sim.SimulatorMain --n 5 --events 40 --cs-requests 3 --seed 42
java -cp target/classes peerdrive.sim.SimulatorMain --help
```

| Option | Meaning |
|---|---|
| `--n` | number of processes |
| `--events` | actions **per process** (each an internal event or a send) |
| `--cs-requests` | critical-section requests per process (Ricart–Agrawala) |
| `--min-delay`, `--max-delay` | message delay in ms |
| `--max-pause` | pause between two actions (also the time spent in the critical section) |
| `--seed` | replay a run; without it a random seed is used and printed |

Each line shows the event name, its Lamport date `H=(i,H)`, its vector clock `V={...}` and what happened (`SEND`, `RECV`, `DEFER` with the timestamp comparison, `ENTER`, `EXIT`). A summary follows at the end.

A seed fixes each process's choices and message delays. The thread scheduler can still interleave the printed lines a little differently between two runs.

### Run the peers (Part 2)

Open one terminal per peer, all at the project root:

```bash
java -cp target/classes peerdrive.peer.PeerMain --name A --port 6001 --dir peerA --bootstrap
java -cp target/classes peerdrive.peer.PeerMain --name B --port 6002 --dir peerB --chunk-delay-ms 30
java -cp target/classes peerdrive.peer.PeerMain --name C --port 6003 --dir peerC --chunk-delay-ms 30
java -cp target/classes peerdrive.peer.PeerMain --name D --port 6004 --dir peerD --join localhost:6002
```

- `--bootstrap` is only for the very first peer. It becomes P1 and the tracker.
- B and C find the tracker by **multicast**. D uses `--join` with B's address, and B redirects it to the tracker.
- If your network blocks multicast, give every peer `--join localhost:6001` (or the address of any running peer).
- `--chunk-delay-ms 30` slows each chunk so the parallel download is visible. `--verbose` also prints chunk and bitfield messages. `--no-multicast` turns discovery off.
- **Ctrl+C** crashes a peer without warning (the others detect it). `quit` leaves cleanly.

### Run the GUI

```bash
java -cp target/classes peerdrive.gui.SimulatorGui                     # Part 1: chronogram (set the parameters, press Run)
java -cp target/classes peerdrive.gui.SimulatorGui --n 3 --seed 42     # same, runs at once (same options as SimulatorMain)

java -cp target/classes peerdrive.gui.PeerGui --demo                   # Part 2: peers A, B, C, D in one program, one window each
java -cp target/classes peerdrive.gui.PeerGui                          # one peer, asks for name, port and how to join
java -cp target/classes peerdrive.gui.PeerGui --name A --port 6001 --dir peerA --bootstrap    # same options as PeerMain
```

- **Simulator window:** hover an event for its dates and message; click it to see what happened before and after it. "Columns" switches between Lamport time (compact, every arrow points right) and the observed order; "Labels" between Lamport dates and vector clocks. **Export PNG** saves the whole chronogram.
- **Peer window:** select a file in the table, then **Get**, **Subscribe**, **Lock**, append lines, **Release**. Double-click a file to download it; right-click a member to ping it. **Quit** leaves cleanly; **Crash** stops the peer without `LEAVE`, like Ctrl+C.
- `--demo` is handy on one screen. For the real thing, start one `PeerGui` per terminal (or per PC) with the same options as the command line.

### Peer commands

```
peers                     list members, marking the tracker and suspected peers
files                     catalog: name, version vector, holders, subscribers
share <path>              add a local file to the catalog
get <file>                download the latest version (chunks from every holder in parallel)
subscribe <file>          follow updates (automatic download)        unsubscribe <file>
lock <file>               Ricart-Agrawala lock (blocks until granted), then syncs the latest version
edit <file> "<text>"      append a line (requires the lock)
release <file>            publish the new version (notifies subscribers) and release the lock
clock                     Lamport clock and vector clock             status    locks, tracker, election
ping <peerId>             debug: watch the clocks change on both sides
quit                      clean LEAVE and exit
```

## Demo

First create two test files at the project root (git ignores both):

```bash
head -c 5000000 /dev/urandom > photo.jpg
echo "notes v1" > notes.txt
```

Start the 4 peers as shown above (or run `PeerGui --demo` and use the buttons), then:

1. **Parallel download.** `share photo.jpg` on A, `get photo.jpg` on B, then on C. C downloads its chunks from A and B at the same time.
2. **Subscriptions.** `subscribe notes.txt` on B and C, then `share notes.txt` on A.
3. **Lock contention.** Type `lock notes.txt` on A and B at the same moment. One gets the lock and the other waits. The log shows the Lamport comparison, for example `DEFER ... ((12,2) > (11,1))`.
4. **Edit and publish.** `edit notes.txt "line from A"`, then `release notes.txt`. The waiting peer gets the lock and syncs the new version first. C, a subscriber, is updated automatically. D isn't, because it isn't subscribed.
5. **Kill the tracker.** Press Ctrl+C in A's terminal. Within a few seconds the others run an election and D (P4, the highest id) prints `I am the new tracker`. `peers`, `files`, `lock`, `edit` and `release` keep working.

Before running the demo again, delete the data folders with `rm -rf peer?`.

### Several PCs

Connect the PCs to the same network (a phone hotspot works; school Wi-Fi often blocks peer-to-peer traffic). Allow Java through the firewall: each peer's TCP port and UDP port 4446 (discovery). If multicast doesn't get through, start the peers with `--join <IP of any running peer>:<its port>`.

## Development

### VS Code

Open the folder and install the **Extension Pack for Java** when VS Code offers it.

- **Tests:** the Testing panel (flask icon), or Terminal → Run Task → **Maven: test**.
- **Build:** Ctrl+Shift+B (**Maven: package**).
- **Run:** in the Run and Debug panel (Ctrl+Shift+D), pick one of these configurations:
  - **Simulator (N=3, 2 CS requests, seed 42)**
  - **Simulator (ask for arguments)**
  - **Peer A** to **Peer D**. Start A first. Each peer opens in its own terminal tab.
  - **GUI: Simulator with chronogram**, **GUI: Peer demo (A, B, C, D in one program)**, and **GUI: Peer A** to **GUI: Peer D**.

The configurations are in `.vscode/launch.json`, and the Maven tasks in `.vscode/tasks.json`.

### Tests

```bash
./mvnw test
```

The suite covers:
- the clocks, including the course's scripted example;
- Ricart–Agrawala unit tests, plus stress runs of 100 simulations each for N = 3, 5 and 10;
- the line protocol and the socket transport (reconnection, deduplication, concurrent senders);
- the tracker, the bully election and multicast discovery;
- full clusters of peers on localhost: membership, locking, file versions, elections after a crash;
- the chronogram model (arrows, critical sections, causal relations) and its rendering without a screen.

### Project layout

```
src/main/java/peerdrive/
  common/     Message, PeerId, PeerInfo, Manifest, message types
  clock/      Lamport and vector clocks, ProcessClock (dates every event)
  events/     event records and listeners (the core never prints)
  mutex/      Ricart-Agrawala (the same class in both parts)
  transport/  Transport interface; simulated transport (Part 1); SocketTransport and line codec (Part 2)
  sim/        Part 1 simulator and its analysis
  tracker/    Part 2 tracker role
  election/   Part 2 bully election
  peer/       Part 2 peer, CLI, file store, downloads, discovery
  gui/        Swing GUI: chronogram and simulator window (Part 1), peer window (Part 2)
src/test/java/peerdrive/   unit, stress and integration tests
```

### Known limitations

Known and accepted for this project:
- Messages are not acknowledged at the link level.
- A peer that is suspected but not yet confirmed dead blocks Ricart–Agrawala until the tracker confirms it.
- As with any bully election over an unreliable network, false elections and short split-brain periods are possible.
