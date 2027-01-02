# Contributing

Work on a feature branch from current main. Preserve protocol v4, encryption, pairing consent, recipient scoping and existing platform behavior. Add regression tests for fixes; never use the public service for load or fuzz tests.

Install Python requirements and Node, then run `npm test` and the Python/browser scripts in `.github/workflows/ci.yml`. Android needs Java 17 and SDK 36; Windows packaging needs a Windows runner and WebView2. Record exact SHA, platform and any skipped checks. Test real LAN/hotspot and install/upgrade separately.

Open a PR for review. GitHub Actions release publication is manual: dispatch **Publish DropBridge release** from main with the full approved SHA. Configure required reviewers on the `release` environment. Do not put signing keys or passwords in git. Render deployment may follow main independently, so check its auto-deploy setting before merging.
