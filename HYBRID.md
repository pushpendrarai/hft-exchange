# Exchange lab · branch preview

[Trading terminal](https://hft-exchange-preview.onrender.com/) · [Monitor](https://hft-exchange-preview.onrender.com/monitor/) · [Original service](https://hft-exchange-lab.onrender.com/)

The preview uses Dockerfile.preview on a separate free Render service with automatic deployments disabled. The root Dockerfile and original service remain unchanged. A free instance may need time to wake. The public sandbox runs the shared Java matching code in one process, holds up to 3,500 commands and loses its book on restart. It exposes no simulated queue indexes. Anyone using the same book can cancel or modify orders. Never enter personal details. There are no broker connections or funds.

## Windows PC

Use PowerShell, JDK 21, Maven 3.9, Node 22 or 24 and Python 3. From a clean copy of the branch, run the following.

```powershell
git clone --branch feat/hybrid-exchange https://github.com/pushpendrarai/hft-exchange.git
Set-Location hft-exchange
npm.cmd --prefix terminal ci
npm.cmd --prefix terminal run build
.\scripts\start.ps1 -Online
```

Open http://127.0.0.1:8710/ or http://127.0.0.1:8710/monitor/. Use .\scripts\stop.ps1 to stop the cluster. Subsequent launches can omit -Online when dependencies are cached. Run .\qa\run.ps1 -Online separately for isolated QA on port 8711, or bash qa/linux.sh on Linux. The failure test intentionally stops the dedicated QA risk JVM. Do not point it at a regular instance.

Gateway, risk, sequencer, matching, OMS and telemetry use independent JVMs. Chronicle Queue stores the stages in runtime/8710. Four 256-slot Disruptor rings route symbols by floorMod(hashCode,4). Each shard is single-writer. Matching publishes in sequence order. MODIFY specifies replacement outstanding quantity. Increasing size or changing price resets priority. Use a fresh ID per command. Check history before retrying after a timeout.

The gateway stops accepting at 50,000 commands or under 1 GiB free disk. Stop all processes before archiving an entire session directory. Never remove individual stage queues. Cold recovery replays history and checks the existing output prefix. Abrupt power loss is outside the durability guarantee. Service duration ends at queue slot acquisition. Elapsed time includes interprocess waits. Browser animation is slowed for inspection. No production latency target is implied.

## Optional public Windows bridge

Pair only an isolated paper dataset. Pairing permits public visitors to view and change the shared Windows paper book. It does not authenticate individual users. No inbound port forwarding is required.

1. Run node relay/keygen.mjs once on the PC. Keep the private PEM in the user profile. Configure only the printed HFT_PUBLIC_KEY on the preview Render service and redeploy the tested revision.
2. Set $env:HFT_RELAY_URL='https://hft-exchange-preview.onrender.com' and run node relay/bridge.mjs in a separate PowerShell. Select Windows in the terminal. Stop the bridge with Ctrl+C. Reconnect manually after idle shutdown.
3. Verify six distinct process IDs and an order trace with real queue indexes. Use a paper-only symbol. The hosted sandbox stays separate.

## Firebase Spark

From the built repository run the following using the Firebase CLI signed into the project owner account. Only classic Hosting is targeted.

```powershell
node scripts/firebase.mjs https://hft-exchange-preview.onrender.com
firebase.cmd deploy --only hosting --project hft-exchange-lab
```

The monitor polls every five seconds for relay status. Agent assignments and phase results come from the last orchestration checkpoint in monitor/report.json. Active flags expire after ten minutes. A saved report remains visible when the relay cannot respond. To refresh a checkpoint, update the timestamp and results, run tests and redeploy the reviewed branch. Keep the original app until Windows and Firebase are both verified.

## Test evidence

The Linux exercise on 15 December 2026 passed nine book suites and eleven integration checks including a killed worker and a full restart. On a small six-client, 24-command run, gateway-to-telemetry median was 19.61 ms and p95 was 33.31 ms. This was a functional test. Reproduce the browser smoke with playwright-core 1.55.0 and @sparticuz/chromium 140.0.0 installed at repository root, the compiled demo on the Java classpath out:gson.jar and node relay/server.mjs running on port 8080. Run node qa/smoke.mjs against this disposable instance only.
