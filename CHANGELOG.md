# Changelog

## [1.1.1](https://github.com/cytechmobile/sendium/compare/v1.1.0...v1.1.1) (2026-12-31)


### Documentation

* verify release notes against shipped behavior ([2d6efe3](https://github.com/cytechmobile/sendium/commit/2d6efe375569e8c1609816ac807add5e282ed3e0))

## [1.1.0](https://github.com/cytechmobile/sendium/compare/v1.0.0...v1.1.0) (2026-12-29)

### Features

* **PostgreSQL worker queues** batch writes to reduce database transactions ([3a2d35f](https://github.com/cytechmobile/sendium/commit/3a2d35fe9bdbbc5b967b4272b28c95aa6b0fa5e7)).
* **Receipt correlator throughput** can be tuned with multiple processing threads and batch dequeues. The default is one thread and one receipt per dequeue. Two threads and batches of 20 are an opt-in starting point from the [PostgreSQL benchmark](https://github.com/cytechmobile/sendium/blob/v1.1.0/docs/14-outbound-storage.md#postgresql).

### Bug Fixes

* **PostgreSQL provider correlation writes** run off the SMPP I/O thread, are committed in batches, and retry after transient database failures ([a5a72fd](https://github.com/cytechmobile/sendium/commit/a5a72fd9fc03c6874ffc78c57ffae3c3389c0ba1)).
* **PostgreSQL queue dequeues** remove at most the requested number of rows ([404ce51](https://github.com/cytechmobile/sendium/commit/404ce51d98190d06f49beefa84af05f7c6e2ca63)).

### Logging

* **First-party application logs** use a consistent text format for operations, outcomes, and named fields. Update parsers that match older message text ([#482](https://github.com/cytechmobile/sendium/pull/482)).

## [1.0.0](https://github.com/cytechmobile/sendium/compare/v0.13.0...v1.0.0) (2026-12-21)


### ⚠ BREAKING CHANGES

* **outbound:** The staged OutboundCoordinator API, Pending/Selected/Routed stores, and their configuration are removed. Start the new standalone pipeline with fresh stores and drain or preserve any existing backlog before cutover. Existing staged data is not migrated. The embedded QueueProvider and router queue integration remain supported.

### Features

* **outbound:** route standalone SMS, DLRs, and MOs through Accepted ([#462](https://github.com/cytechmobile/sendium/issues/462)) ([cc6a87b](https://github.com/cytechmobile/sendium/commit/cc6a87b21ea5853bc8169dfe21c953ce1fa8d79b))


### Documentation

* explain Sendium configuration for one HTTP client and one SMPP provider ([aaf1482](https://github.com/cytechmobile/sendium/commit/aaf14826bd30159f5a95602b6064e6044e0f83c7))

## [0.13.0](https://github.com/cytechmobile/sendium/compare/v0.12.0...v0.13.0) (2026-12-11)


### Features

* **outbound:** route SMS, DLRs, and MOs through an in-memory Accepted queue ([#442](https://github.com/cytechmobile/sendium/issues/442)) ([2794469](https://github.com/cytechmobile/sendium/commit/2794469a6cc3981e425b5be8f0ae7f41ad77382b))

## [0.12.0](https://github.com/cytechmobile/sendium/compare/v0.11.0...v0.12.0) (2026-12-02)


### Features

* **smpp:** configure client and listener socket transports ([69716f5](https://github.com/cytechmobile/sendium/commit/69716f5d51ab2be47ed1ee24cb1f3fa0c150dc6e))


### Bug Fixes

* **smpp:** use transport-aware Netty 4.2 event loops ([666fb0c](https://github.com/cytechmobile/sendium/commit/666fb0cda2de13876ddd3d34e9123a4f21e0da2f))

## [0.11.0](https://github.com/cytechmobile/sendium/compare/v0.10.0...v0.11.0) (2026-11-27)


### Features

* **dlr:** add bounded memory and disabled receipt handling ([#424](https://github.com/cytechmobile/sendium/issues/424)) ([2c9a9ec](https://github.com/cytechmobile/sendium/commit/2c9a9ec6c07da5237f2aab4701deb80f21b7c9bf))
* **worker:** add simulated outbound delivery ([35bcfc8](https://github.com/cytechmobile/sendium/commit/35bcfc88c9a20e5bb0b56dfec323115f67080e9f))


### Bug Fixes

* **deps:** migrate Sendium to Quarkus 4 ([dcc974d](https://github.com/cytechmobile/sendium/commit/dcc974dcfa5775d0867eeea90eba232c90890bf0))


### Documentation

* illustrate Sendium SMS connectivity in README ([0548ab0](https://github.com/cytechmobile/sendium/commit/0548ab0eee991ded1a8f61cd1560d500ec911ac2))

## [0.10.0](https://github.com/cytechmobile/sendium/compare/v0.9.0...v0.10.0) (2026-11-20)


### Features

* **dlr:** Add opt-in SQLite-backed DLR storage for delivery receipts ([#411](https://github.com/cytechmobile/sendium/issues/411)) ([5960070](https://github.com/cytechmobile/sendium/commit/596007002a0ecbdd58de5cc80b0820ac4642a166))

## [0.9.0](https://github.com/cytechmobile/sendium/compare/v0.8.0...v0.9.0) (2026-11-18)


### Features

* **storage:** add durable filesystem pending storage ([#401](https://github.com/cytechmobile/sendium/issues/401)) ([8d0eec5](https://github.com/cytechmobile/sendium/commit/8d0eec5d905024a16a47fdb0c3492501450d0ce3)), closes [#339](https://github.com/cytechmobile/sendium/issues/339)
* **storage:** add filesystem recovery for selected and routed outbound work ([#406](https://github.com/cytechmobile/sendium/issues/406)) ([8347c21](https://github.com/cytechmobile/sendium/commit/8347c2176447348583974531a07a92f36950a146)), closes [#345](https://github.com/cytechmobile/sendium/issues/345)

## [0.8.0](https://github.com/cytechmobile/sendium/compare/v0.7.0...v0.8.0) (2026-11-13)


### Features

* **observability:** add SMS operational metrics and Grafana dashboards ([#394](https://github.com/cytechmobile/sendium/issues/394)) ([f74e036](https://github.com/cytechmobile/sendium/commit/f74e03655d5513b9da42e5e2d5b6895186edda17)), closes [#383](https://github.com/cytechmobile/sendium/issues/383)

## [0.7.0](https://github.com/cytechmobile/sendium/compare/v0.6.1...v0.7.0) (2026-11-06)


### Features

* **api:** add native JSON message submission and receipt callbacks ([#387](https://github.com/cytechmobile/sendium/issues/387)) ([e2cacb5](https://github.com/cytechmobile/sendium/commit/e2cacb5f51fc8680f2ca8fa29b61b4e3022861e0)), closes [#384](https://github.com/cytechmobile/sendium/issues/384)
* **storage:** coordinate outbound message ownership across processing stages ([#351](https://github.com/cytechmobile/sendium/issues/351)) ([94d82c7](https://github.com/cytechmobile/sendium/commit/94d82c7ff1b0dcaa2d251e0e092eb3842b2ec104))
* **storage:** define pending-message contracts and CBOR envelope ([#355](https://github.com/cytechmobile/sendium/issues/355)) ([63abda7](https://github.com/cytechmobile/sendium/commit/63abda7dec62e8320a9d60490ebecd7746018944)), closes [#343](https://github.com/cytechmobile/sendium/issues/343)


### Bug Fixes

* **http:** correct Kannel delivery-report compatibility ([#386](https://github.com/cytechmobile/sendium/issues/386)) ([34a0590](https://github.com/cytechmobile/sendium/commit/34a0590ce7249c9e5c933a215c819ea40fd19bc7)), closes [#375](https://github.com/cytechmobile/sendium/issues/375) [#385](https://github.com/cytechmobile/sendium/issues/385)

## [0.6.1](https://github.com/cytechmobile/sendium/compare/v0.6.0...v0.6.1) (2026-11-03)


### Bug Fixes

* batch provider DLR persistence off SMPP event loops ([86aea4a](https://github.com/cytechmobile/sendium/commit/86aea4a2d63a2a23a4568ca8ddcfa7bb5394ff66))
* **dlr:** raise HTTP receipt dispatch batch to 500 ([fcc0a37](https://github.com/cytechmobile/sendium/commit/fcc0a37db368eee3b746c722ed7a244b0d1f2936))


### Documentation

* prefer simple and proportionate agent solutions ([f76c3e5](https://github.com/cytechmobile/sendium/commit/f76c3e54e7b0d9cf966cc91915d4e6f2e9e06be0))

## [0.6.0](https://github.com/cytechmobile/sendium/compare/v0.5.1...v0.6.0) (2026-10-23)

### Features

* **performance:** add reproducible local and AWS benchmarking for HTTP and SMPP, with automated deployment, reporting, and cleanup.

### Bug Fixes

* **dlr:** retain provider correlations for seven days ([7bb60b6](https://github.com/cytechmobile/sendium/commit/7bb60b658cbb93f0f25f4ab440aacd696f917d6a)).

## [0.5.1](https://github.com/cytechmobile/sendium/compare/v0.5.0...v0.5.1) (2026-09-16)


### Bug Fixes

* **converter:** deploy under dedicated path ([51b1ce9](https://github.com/cytechmobile/sendium/commit/51b1ce9ea15024d745a3969b4854641bd772685d))

## [0.5.0](https://github.com/cytechmobile/sendium/compare/v0.4.2...v0.5.0) (2026-09-15)


### Features

* **core:** make DLR persistence optional ([fdfc485](https://github.com/cytechmobile/sendium/commit/fdfc485d6efee7be534af8e6f418c9a3468683b6))
* **deploy:** add PostgreSQL quick start ([e9a67b2](https://github.com/cytechmobile/sendium/commit/e9a67b2ca596ec6a2d3ffa2523d767d627320673))
* **dlr:** add PostgreSQL message state storage ([289ddde](https://github.com/cytechmobile/sendium/commit/289ddde23a68396fce3a466ac2d343428d90d885))
* **dlr:** add PostgreSQL schema migration ([c6fc49d](https://github.com/cytechmobile/sendium/commit/c6fc49d29ddc25c6356396eab7c4fb61ce544921))
* **dlr:** make downstream delivery durable ([f015294](https://github.com/cytechmobile/sendium/commit/f015294dbbf3936a9fea5fd8d8ef3425e226935a))
* **dlr:** make PostgreSQL the default backend ([29035f2](https://github.com/cytechmobile/sendium/commit/29035f2da5e722e1fa2e50f5fd820f5cc4388161))
* **dlr:** persist unpushed receipts in PostgreSQL ([8cf10d6](https://github.com/cytechmobile/sendium/commit/8cf10d6f4f27b5108ad47f6b33a27c07bb92074c))
* **dlr:** wire configurable storage backend ([54c6161](https://github.com/cytechmobile/sendium/commit/54c61616f5582d29d6fc78e0d28249464db59b12))


### Bug Fixes

* **dlr:** harden PostgreSQL persistence ([65f562c](https://github.com/cytechmobile/sendium/commit/65f562ce08ba3792dffd3f26f45c8167604ea145))
* **dlr:** lease HTTP callback attempts ([047e7ee](https://github.com/cytechmobile/sendium/commit/047e7ee4087a9d66080b2a2dc75d677eda69b367))
* **dlr:** lease SMPP delivery attempts ([153beee](https://github.com/cytechmobile/sendium/commit/153beeea13f604a5c86e5cd8d422541553acac4d))
* **dlr:** reject HTTP redirect responses ([3c72859](https://github.com/cytechmobile/sendium/commit/3c728593bf7465a18ffd44954882f57c0b17188c))
* **dlr:** retry HTTP callbacks hourly ([44ebb93](https://github.com/cytechmobile/sendium/commit/44ebb93bd3ff51f5bb7c48b0db11333482fc3cdb))
* **http:** persist DLR state before queueing ([49aa113](https://github.com/cytechmobile/sendium/commit/49aa1136fc37967a6f773271cbba9049f07eaaa1))
* **smpp:** acknowledge before persistence ([c2fb549](https://github.com/cytechmobile/sendium/commit/c2fb549eb958b7d9df40f95e5e7d8aacfd96da2f))
* **smpp:** persist submissions before acknowledgement ([2485f8b](https://github.com/cytechmobile/sendium/commit/2485f8bc0267f736e344919b517568957191a70c))
* **test:** await container removal before restart ([bd0a618](https://github.com/cytechmobile/sendium/commit/bd0a6183a3cd263a68fc761fa751979fc533a75c))
* **test:** harden native metric polling ([3983018](https://github.com/cytechmobile/sendium/commit/3983018f7d5cd8d5c74b465dfd38131ba4ca6db9))


### Performance Improvements

* **dlr:** parallelize HTTP callback delivery ([26edee7](https://github.com/cytechmobile/sendium/commit/26edee78e44a7b923ca71e5bcacadf3fac28d426))


### Documentation

* **dlr:** detail provider correlation flow ([3e8f9a1](https://github.com/cytechmobile/sendium/commit/3e8f9a10c62469e717b69572f890f0daed06dc36))
* **dlr:** document PostgreSQL operations ([3417fe9](https://github.com/cytechmobile/sendium/commit/3417fe9cbe2e4f5bee5769acee8733847c9fe1f5))

## [0.4.2](https://github.com/cytechmobile/sendium/compare/v0.4.1...v0.4.2) (2026-09-03)


### Documentation

* add quickstart resource requirements ([b3fe37c](https://github.com/cytechmobile/sendium/commit/b3fe37ce60686b179d547a17554dc33c37858f81))
* add repository agent workflow ([fa9bc2e](https://github.com/cytechmobile/sendium/commit/fa9bc2e54cfcc3bf30236dc6cd511de32ed0b5ac))

## [0.4.1](https://github.com/cytechmobile/sendium/compare/v0.4.0...v0.4.1) (2026-08-12)


### Bug Fixes

* **checkstyle:** remove obsolete JavadocStyle check ([f67d4ec](https://github.com/cytechmobile/sendium/commit/f67d4ecb6f9dd2636136a3d444a898e3d2641432))

## [0.4.0](https://github.com/cytechmobile/sendium/compare/v0.3.2...v0.4.0) (2026-08-12)


### Features

* add secure quick-start installer ([5a899f3](https://github.com/cytechmobile/sendium/commit/5a899f3df7d4ed59f649ce3cd1b72aaf97cb31b5))

## [0.3.2](https://github.com/cytechmobile/sendium/compare/v0.3.1...v0.3.2) (2026-07-09)


### Bug Fixes

* **core:** cover StandardMessage byte JSON handling ([f4cf8d6](https://github.com/cytechmobile/sendium/commit/f4cf8d65fbb98de8c5dd0ec53770201b9deff0e1))

## [0.3.1](https://github.com/cytechmobile/sendium/compare/v0.3.0...v0.3.1) (2026-07-02)


### Bug Fixes

* **deps:** release Quarkus platform upgrade ([085863b](https://github.com/cytechmobile/sendium/commit/085863bb3330be7b78da2488b1cc80072b588227))

## [0.3.0](https://github.com/cytechmobile/sendium/compare/v0.2.7...v0.3.0) (2026-06-15)


### Features

* **conf:** add browser-based Kannel migration converter ([b4c36dc](https://github.com/cytechmobile/sendium/commit/b4c36dcd1b4d311c3f7cdef14f572f032ced542e))
* **converter:** Added migrator handling on routing rules ([b5c8cc8](https://github.com/cytechmobile/sendium/commit/b5c8cc8ad7da2f13961b96aaf932ccebb3f4539c))

## [0.2.7](https://github.com/cytechmobile/sendium/compare/v0.2.6...v0.2.7) (2026-06-09)


### Bug Fixes

* **smpp:** avoid leaking pending session contexts on rejected binds ([d6c83c1](https://github.com/cytechmobile/sendium/commit/d6c83c1150a1bc9e486ccddf248d5a6422ef81c2))

## [0.2.6](https://github.com/cytechmobile/sendium/compare/v0.2.5...v0.2.6) (2026-06-03)


### Bug Fixes

* **ci:** merge dependabot PR by explicit number ([ba1793c](https://github.com/cytechmobile/sendium/commit/ba1793c86f47457eb9309b84f547f19fb54a54ba))

## [0.2.5](https://github.com/cytechmobile/sendium/compare/v0.2.4...v0.2.5) (2026-06-02)


### Reverts

* **ci:** revert auto-merge-release-snapshot ([cf29ba8](https://github.com/cytechmobile/sendium/commit/cf29ba885f3922b4bbf92b4eea0a67f9f3b8d27e))

## [0.2.4](https://github.com/cytechmobile/sendium/compare/v0.2.3...v0.2.4) (2026-06-02)


### Bug Fixes

* **DLR:** Avoid creating the MVStore when the service is unused ([a57fa55](https://github.com/cytechmobile/sendium/commit/a57fa55afcb76fa42d410cfede20b20c2c5cc480))

## [0.2.3](https://github.com/cytechmobile/sendium/compare/v0.2.2...v0.2.3) (2026-06-01)


### Bug Fixes

* **release:** keep sendium-core dependencyManagement version in lockstep on release ([2dd8eba](https://github.com/cytechmobile/sendium/commit/2dd8eba765afbf9a9667c1152e5d9c06faf1c365))

## [0.2.2](https://github.com/cytechmobile/sendium/compare/v0.2.1...v0.2.2) (2026-06-01)


### Documentation

* Polish public docs and metadata ([5651af4](https://github.com/cytechmobile/sendium/commit/5651af427b31c1ee99aec325290581b016a702a0))

## [0.2.1](https://github.com/cytechmobile/sendium/compare/v0.2.0...v0.2.1) (2026-05-29)


### Bug Fixes

* **smpp:** route UDH multipart SMS ([445beb3](https://github.com/cytechmobile/sendium/commit/445beb3bd45c37a698b2dbde435f982a294a0882))


### Documentation

* **features:** Added a clear Current Features section ([7589134](https://github.com/cytechmobile/sendium/commit/75891349a8f61b06165202fa23a861a2efc090da))

## [0.2.0](https://github.com/cytechmobile/sendium/compare/v0.1.0...v0.2.0) (2026-05-25)


### Features

* **DLR:** Persist and replay unpushed SMPP DLRs ([69658d2](https://github.com/cytechmobile/sendium/commit/69658d2e77dfedc5e45bde01fa92b39b6c58bae2))


### Bug Fixes

* **release:** remove Maven self dependency cycle ([02e8282](https://github.com/cytechmobile/sendium/commit/02e828290acf292995e5a2fa51967c211106265b))

## Changelog

All notable changes to this project will be documented in this file.

This changelog is maintained by [Release Please](https://github.com/googleapis/release-please) from Conventional Commit messages.
