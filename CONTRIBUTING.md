# Contributing to DeathBan Pro

Thank you for your interest in contributing to DeathBan Pro! This document provides guidelines for contributing to the project.

## Getting Started

### Prerequisites

- JDK 25 (required). Java 21 cannot build or run this version; Minecraft 1.21 servers should use release v1.3.0-alpha.2
- Gradle 9.9.4 (wrapper included)
- A Paper 26.3 server for testing (the devcontainer uses build 278)

### Setting Up Development Environment

1. Fork the repository
2. Clone your fork:

   ```bash
   git clone https://github.com/YOUR_USERNAME/deathban-pro.git
   cd deathban-pro
   ```

3. Build the project:

   ```bash
   ./gradlew build
   ```

4. Run tests:

   ```bash
   ./gradlew test
   ```

## Development Workflow

### Branching

- Create feature branches from `main`
- Use descriptive branch names: `feat/add-placeholder-api`, `fix/ban-duration-parsing`

### Commit Messages

We use conventional commits:

- `feat:` New feature
- `fix:` Bug fix
- `docs:` Documentation only
- `refactor:` Code change that neither fixes a bug nor adds a feature
- `test:` Adding or updating tests
- `chore:` Maintenance tasks

Examples:

```
feat: add PlaceholderAPI integration
fix: correct ban duration calculation for edge cases
docs: update README with new commands
```

### Code Style

- Follow Kotlin coding conventions
- Use 4 spaces for indentation
- Keep lines under 120 characters when practical
- Add KDoc comments for public APIs

### Testing

- Write unit tests for new functionality
- Ensure all tests pass before submitting PR
- Manual test on a Minecraft server when possible
- `bash scripts/paper-smoke.sh` boots Paper 26.3 build 278 with the built jar and checks that the plugin enables. CI runs the same script, and runs it again on Paper 26.4 build 62, which Paper marks ALPHA. To do that locally: `PAPER_VERSION=26.4 PAPER_BUILD=62 bash scripts/paper-smoke.sh`.
- `bash scripts/e2e/run.sh` (Java 25 and Node.js) boots the same Paper build and joins it with a headless protocol client. It checks what the client is sent: the death-ban title and its timings, the kick, the login denial while banned, the return title and message, a MiniMessage value in messages.yml, how a bad config.yml is refused on reload and at startup, that a new player's death in the grace period does not ban, death-cause rules (a `/kill` death of an ignored cause does not ban, an unknown damage type is refused on reload, and a fall bans for its rule's length), and the plugin API through a test plugin it installs from `build/libs/e2e/DeathBanApiProbe.jar` (`./gradlew build` makes it): the API's events, a query and a pardon through the API, and a ban the test plugin cancels. It uses ports 25567 and 25587 (`E2E_PORT`, `RCON_PORT`). CI runs it on every pull request. It does not show how the vanilla client draws any of this.

## Submitting Changes

### Pull Request Process

1. Update documentation if needed
2. Add tests for new functionality
3. Ensure CI passes
4. Request review from maintainers

### Pull Request Guidelines

- Keep PRs focused on a single concern
- Provide a clear description of changes
- Reference related issues
- Be responsive to feedback

## Reporting Bugs

Use the GitHub issue template for bug reports. Include:

- Server software and version
- Plugin version
- Steps to reproduce
- Expected vs actual behavior
- Relevant logs

## Feature Requests

Open an issue using the feature request template. Describe:

- The use case
- Proposed solution
- Any alternatives considered

## Code of Conduct

Be respectful and constructive in all interactions. We're all here to make a great plugin together.

## Questions?

Open a discussion on GitHub or reach out to the maintainers.

## License

By contributing, you agree that your contributions will be licensed under the MIT License.
