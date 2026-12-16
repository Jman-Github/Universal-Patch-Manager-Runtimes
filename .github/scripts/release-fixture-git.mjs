// Only for temporary repositories used by the release integration tests.
export function initReleaseFixture(git) {
  git("init", "-b", "main");
  git("config", "--local", "user.name", "Fixture");
  git("config", "--local", "user.email", "fixture@example.invalid");
  // Synthetic history must never invoke the developer's signing agent.
  git("config", "--local", "commit.gpgSign", "false");
  git("config", "--local", "tag.gpgSign", "false");
  git("config", "--local", "core.autocrlf", "false");
}
