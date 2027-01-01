# Contributing

## Pull request requirements

Every pull request must satisfy all of the following before review:

1. **Scoped diff**: One issue or feature per PR. Keep changes minimal and directly tied to the goal.
2. **Pre-commit hooks pass**: Run `pre-commit run --all-files` (see `.pre-commit-config.yaml`). The hooks require `clang-format`, `cmake-format`, `ktlint` and `xmllint` in `PATH`.
3. **Tests pass**: Run `./gradlew :shared:jvmTest :desktopApp:test`, and `./gradlew :androidApp:testDebugUnitTest` when changing Android code. When changing desktop playback, browser, window or shutdown code, also run `./gradlew :desktopApp:e2eTest` on a Linux PC. It drives the real app in a hidden KWin session and does not run on CI. It needs `kwin_wayland`, `spectacle`, PipeWire with WirePlumber, `pactl`, `parec` and `ffmpeg` with libx264. Screenshots and logs of failed tests are in `build/debug/desktopApp/reports/e2eTest`.
4. **Build succeeds**: Build every platform your change affects (see [Building](README.md#building)). Changes in `shared/` affect both Android and desktop. State in the PR which platforms you could not build or test.
5. **AI disclosure filled**: Include the AI Disclosure section in the PR description (see below).

## License

By submitting a contribution, you agree to license it under the [GNU General Public License v3.0 or later](LICENSE), and confirm that you have the right to do so. List new third-party code, libraries, models and data in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md). Their licenses must be compatible with the GPL. If the app bundles them, also add their license texts with [`tools/licenses.py`](tools/licenses.py).

## AI-assisted contributions

AI-assisted PRs are accepted only from capable frontier models with human review of every line.
Please do not generate PRs with small models. They produce a lot of low-quality code and many bugs.

Include this section in every PR description:

```markdown
## AI Disclosure
- AI Tool(s): <!-- Claude Code, Codex, Antigravity -->
- Model(s): <!-- Opus-<version>, Astra-<version>, Gemini-<version> -->
```

- State exact model names. Ignore if no AI was used.
- Verify every generated line yourself: confirm the change compiles, tests pass, and no dead code, unused abstractions, or unrequested edits remain.

## Reporting issues

Include reproduction steps, expected vs. actual behavior, Fermata version, platform and OS version, and relevant logs. For Android Auto issues, also include the head unit / car model.
