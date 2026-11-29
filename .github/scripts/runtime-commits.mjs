import {execFileSync, spawnSync} from "node:child_process";
import {analyzeCommits as analyze} from "@semantic-release/commit-analyzer";
import {generateNotes as notes} from "@semantic-release/release-notes-generator";
import angular from "conventional-changelog-angular";
import {affectsRuntime, lineScopedPaths, runtimes} from "./runtime-release-config.mjs";
import {
  buildInputReader, catalogPath, hasRuntimeBuildInputs, isNonReleasePath, unchangedProductionScript,
} from "./runtime-build-inputs.mjs";

const diffTree = ["diff-tree", "--root", "--no-renames"];
const historyBuffer = 32 * 1024 * 1024;

function mergeComparisons({commits, cwd, lastRelease, nextRelease}) {
  const merges = execFileSync("git", ["log", "--no-walk=unsorted", "--merges", "--format=%H %P", "--stdin"],
    {cwd, encoding: "utf8", input: commits.map(({hash}) => hash).join("\n") + "\n"}).trim();
  if (!merges) return new Map();

  // A topic branch can merge in code already on the release branch. Compare
  // with its newest parent on the release branch's first-parent history.
  const history = execFileSync("git", ["rev-list", "--first-parent", nextRelease?.gitHead ?? "HEAD"],
    {cwd, encoding: "utf8"}).trim().split("\n");
  const releaseOrder = new Map(history.map((hash, index) => [hash, index]));
  const order = parent => releaseOrder.get(parent) ?? Infinity;
  const publishedHead = lastRelease?.gitHead;
  const publishedHistory = new Set(publishedHead ? execFileSync("git", ["rev-list", publishedHead],
    {cwd, encoding: "utf8"}).trim().split("\n") : []);
  return new Map(merges.split("\n").map(line => {
    const [hash, ...parents] = line.split(" ");
    if (parents.every(parent => publishedHistory.has(parent))) {
      return [hash, {base: publishedHead, publishedParentCount: parents.length}];
    }
    const firstParentBase = parents.reduce((latest, parent) => order(parent) < order(latest) ? parent : latest);
    const base = releaseOrder.has(firstParentBase) ? firstParentBase :
      parents.find(parent => publishedHistory.has(parent)) ?? firstParentBase;
    return [hash, {base}];
  }));
}

function changedPaths(cwd, revisions) {
  return execFileSync("git", ["--literal-pathspecs", ...diffTree, "--no-commit-id", "--name-only", "-r", "-z", ...revisions],
    {cwd, encoding: "utf8"}).split("\0").filter(Boolean);
}

function treePaths(cwd, revision) {
  return execFileSync("git", ["ls-tree", "-r", "--name-only", "-z", revision],
    {cwd, encoding: "utf8", maxBuffer: historyBuffer}).split("\0").filter(Boolean);
}

function diffAffectsRuntime(runtime, cwd, revisions, paths, readInputs, releaseInputs) {
  // CI/docs-only commits need no Gradle model. Other paths can belong to a
  // project reached through a release dependency, including a new project.
  const [before, after] = paths.some(path => !isNonReleasePath(path)) ?
    readInputs(revisions) : [];
  const snapshots = before && after ? [before, after] : [];
  const relevantPaths = paths.filter(path => !unchangedProductionScript(path, snapshots));
  const catalogModeled = hasRuntimeBuildInputs(runtime, snapshots);
  const changedLines = {};
  for (const path of relevantPaths.filter(path => lineScopedPaths.includes(path) &&
      !(catalogModeled && path === catalogPath))) {
    const patch = execFileSync("git", [...diffTree, "-p", "--no-color",
      "--no-ext-diff", "--unified=0", ...revisions, "--", path],
      {cwd}).toString();
    const lines = [];
    let inHunk = false;
    for (const line of patch.split("\n")) {
      if (line.startsWith("diff --git ")) inHunk = false;
      else if (line.startsWith("@@ ")) inHunk = true;
      // Source lines beginning with ++ or -- are not file headers inside a hunk.
      else if (inHunk && /^[+-]/.test(line)) lines.push(line.slice(1));
    }
    changedLines[path] = lines;
  }
  const historicalImpact = affectsRuntime(runtime, relevantPaths, changedLines, snapshots);
  if (historicalImpact || !releaseInputs || !snapshots.length) return historicalImpact;
  return affectsRuntime(runtime, relevantPaths, changedLines, [...snapshots, releaseInputs]);
}

function changesAlreadyPresent(cwd, commit, target, paths) {
  // Use the candidate's parent as the base to simulate applying just that commit.
  const merge = spawnSync("git", ["merge-tree", "--write-tree", "--no-messages",
    "--merge-base=" + commit + "^", target, commit], {cwd, encoding: "utf8"});
  if (merge.status !== 0) return false;
  const mergedTree = merge.stdout.trim();
  return !changedPaths(cwd, [target, mergedTree]).some(path => paths.has(path));
}

function pendingPathHistory(cwd, tip, pendingPaths, published) {
  const range = revision => published ? published + ".." + revision : revision;
  const changes = execFileSync("git", ["log", "--diff-merges=separate", "--find-renames=50%",
    "--diff-filter=DR", "--name-status", "--format=", "-z", range(tip)],
    {cwd, encoding: "utf8", maxBuffer: historyBuffer}).split("\0");
  const historyAt = (revision, file) => execFileSync("git", ["--literal-pathspecs", "log", "--diff-merges=separate",
    "--follow", "--find-renames=50%", "--name-status", "--format=%H %P", "-z", range(revision), "--", file],
    {cwd, encoding: "utf8", maxBuffer: historyBuffer}).split("\0");
  const destinations = new Set();
  const removedPaths = new Set();
  for (let index = 0; index < changes.length - 1;) {
    const status = changes[index++];
    const path = changes[index++];
    if (pendingPaths.has(path)) removedPaths.add(path);
    if (status.startsWith("R")) {
      const destination = changes[index++];
      if (pendingPaths.has(destination)) destinations.add(destination);
    }
  }

  const deletedPaths = new Set(published ? changedPaths(cwd, ["--diff-filter=D", published, tip]) : []);
  const recreated = new Set([...removedPaths].filter(path => !deletedPaths.has(path)));

  const priorPaths = new Map();
  const discardedCommits = new Map();
  for (const file of new Set([...destinations, ...recreated])) {
    let history = historyAt(tip, file);
    let introduced;
    for (let index = 0; index < history.length - 1;) {
      const [hash, ...parents] = history[index].trim().split(" ");
      const status = history[index + 1]?.trim();
      if (!/^(?:[ADMTUXB]|[RC]\d{3})$/.test(status)) break;
      const copy = status.startsWith("C");
      const destination = copy || status.startsWith("R") ? history[index + 3] : undefined;
      const path = copy ? destination : history[index + 2];
      if (!path) break;
      index += destination ? 4 : 3;
      if (parents.length > 1) {
        // Parent-relative additions can be files inherited from another branch.
        if (!status.startsWith("R")) continue;
        const inheritedFrom = parents.find(parent => !changedPaths(cwd, [parent, hash, "--", destination]).length);
        if (inheritedFrom) {
          // Follow the unchanged file from its parent instead of the apparent rename.
          history = historyAt(inheritedFrom, destination);
          index = 0;
          continue;
        }
      }
      if (destination === file || (status === "A" && path === file)) introduced ??= hash;
      // A file can pass through another name and return to the same path.
      if (path !== file || recreated.has(file)) {
        if (!priorPaths.has(hash)) priorPaths.set(hash, new Map());
        const aliases = priorPaths.get(hash);
        if (!aliases.has(path)) aliases.set(path, new Set());
        aliases.get(path).add(file);
      }
      // A copy starts a new file. Its source has a separate history.
      if (status === "A" || copy) break;
    }

    // Earlier edits belong to a different incarnation of this file.
    if (introduced && recreated.has(file)) {
      const ancestors = execFileSync("git", ["rev-list", introduced],
        {cwd, encoding: "utf8", maxBuffer: historyBuffer});
      const earlier = new Set(ancestors.trim().split("\n"));
      earlier.delete(introduced);
      discardedCommits.set(file, earlier);
    }
  }
  const pathCommits = new Map();
  function commitsForPath(file) {
    if (!pathCommits.has(file)) {
      const log = execFileSync("git", ["--literal-pathspecs", "rev-list", range(tip), "--", file],
        {cwd, encoding: "utf8", maxBuffer: historyBuffer});
      pathCommits.set(file, new Set(log.trim().split("\n")));
    }
    return pathCommits.get(file);
  }

  return {priorPaths, discardedCommits, deletedPaths, commitsForPath};
}

export function filterCommits(runtime, context, readInputs = buildInputReader(context.cwd, runtimes), pending) {
  if (!context.commits.length) return [];
  const {cwd, lastRelease, nextRelease} = context;
  const comparisons = mergeComparisons(context);
  const published = pending && lastRelease?.gitHead;
  const tip = nextRelease?.gitHead ?? "HEAD";
  const descendants = published ? new Set(execFileSync("git",
    ["rev-list", "--ancestry-path", published + ".." + tip],
    {cwd, encoding: "utf8", maxBuffer: historyBuffer}).trim().split("\n")) : null;
  return context.commits.filter(commit => {
    const comparison = comparisons.get(commit.hash);
    const revisions = comparison ? [comparison.base, commit.hash] : [commit.hash];
    let paths = changedPaths(context.cwd, revisions);
    if (comparison?.publishedParentCount && paths.length) {
      const mergePaths = new Set(changedPaths(context.cwd, ["--diff-merges=combined", commit.hash]));
      if (comparison.publishedParentCount === 2) {
        // Recreating the automatic merge also exposes explicit resolutions that match a parent.
        for (const path of changedPaths(context.cwd, ["--diff-merges=remerge", commit.hash])) {
          mergePaths.add(path);
        }
      }
      paths = paths.filter(path => mergePaths.has(path));
    }
    const prior = pending?.priorPaths.get(commit.hash);
    if (pending) {
      paths = paths.filter(path => prior?.has(path) ||
        (pending.paths.has(path) && !pending.discardedCommits.get(path)?.has(commit.hash)));
      if (paths.some(path => pending.deletedPaths.has(path) && !prior?.has(path))) {
        // Earlier edits can still ship under a new name, which priorPaths records.
        const deletions = new Set(changedPaths(cwd, ["--diff-filter=D", ...revisions]));
        paths = paths.filter(path => prior?.has(path) || !pending.deletedPaths.has(path) || deletions.has(path));
      }
      if (!comparison && !pending.firstParentHistory.has(commit.hash)) {
        // A merge can keep a side branch's changes to one file and discard its changes to another.
        paths = paths.filter(path => prior?.has(path) || pending.commitsForPath(path).has(commit.hash));
      }
    }
    if (!diffAffectsRuntime(runtime, cwd, revisions, paths, readInputs)) return false;
    if (!descendants || comparison || descendants.has(commit.hash)) return true;

    // Git can apply a topic change to the published filename instead of the topic filename.
    const replayPaths = new Set(paths.flatMap(path => [path, ...(prior?.get(path) ?? [])]));
    return !changesAlreadyPresent(cwd, commit.hash, published, replayPaths);
  });
}

function retainedCommits(runtime, cwd, tip, published, readInputs) {
  const range = published ? published + ".." + tip : tip;
  const log = execFileSync("git", ["log", "--topo-order", "--boundary", "--format=%H %T %P", range],
    {cwd, encoding: "utf8", maxBuffer: historyBuffer}).trim();
  const retained = new Set();
  const firstParentHistory = new Set();
  if (!log) return {retained, firstParentHistory};

  const history = log.split("\n").map(line => line.trim().split(" "));
  const trees = new Map(history.map(([hash, tree]) => [hash, tree]));
  retained.add(history[0][0]);
  firstParentHistory.add(history[0][0]);
  for (const [hash, tree, firstParent, ...otherParents] of history) {
    if (!retained.has(hash) || !firstParent) continue;
    retained.add(firstParent);
    if (firstParentHistory.has(hash)) firstParentHistory.add(firstParent);
    if (!otherParents.length || trees.get(firstParent) === tree) continue;

    // Dependencies carried by the merge can become runtime inputs again before publication.
    const revisions = [firstParent, hash];
    const [releaseInputs] = readInputs([tip, tip]);
    if (!diffAffectsRuntime(runtime, cwd, revisions, changedPaths(cwd, revisions), readInputs, releaseInputs)) continue;
    for (const parent of otherParents) retained.add(parent);
  }
  return {retained, firstParentHistory};
}

function releaseCandidates(runtime, context) {
  // Semantic Release applies these markers to analysis, but passes all commits to notes.
  const commits = context.commits.filter(({message}) => !/\[skip\s+release]|\[release\s+skip]/i.test(message));
  if (!commits.length) return [];

  const {cwd, lastRelease, nextRelease} = context;
  const readInputs = buildInputReader(cwd, runtimes);
  const tip = nextRelease?.gitHead ?? "HEAD";
  const published = lastRelease?.gitHead;
  // A first release can only ship files that are still present at its tip.
  const revisions = [published, tip];
  const paths = new Set(published
    ? changedPaths(cwd, revisions).filter(path => diffAffectsRuntime(runtime, cwd, revisions, [path], readInputs))
    : treePaths(cwd, tip));
  if (!paths.size) return [];

  const {retained, firstParentHistory} = retainedCommits(runtime, cwd, tip, published, readInputs);
  const keptCommits = commits.filter(({hash}) => retained.has(hash));
  if (!keptCommits.length) return [];

  const pending = {paths, firstParentHistory, ...pendingPathHistory(cwd, tip, paths, published)};
  return filterCommits(runtime, {...context, commits: keptCommits}, readInputs, pending);
}

export async function analyzeCommits({runtime, analysis}, context) {
  return analyze(analysis, {...context, commits: releaseCandidates(runtime, context)});
}

export async function generateNotes({runtime, analysis}, context) {
  const commits = releaseCandidates(runtime, context);
  const logger = {log() {}};
  const eligibility = await Promise.all(commits.map(commit =>
    analyze(analysis, {...context, logger, commits: [commit]})));
  const eligible = new Set(commits.filter((_, index) => eligibility[index]).map(({hash}) => hash));
  const {writer} = await angular();

  // Pass the full scoped list so the notes generator can cancel matching revert pairs.
  return notes({preset: analysis.preset, writerOpts: {
    transform(commit, writerContext) {
      if (!eligible.has(commit.hash)) return;
      const formatted = writer.transform(commit, writerContext);
      if (formatted) return formatted;

      // Angular omits non-breaking build commits, including our explicit patch rule.
      return {
        ...writer.transform({...commit, type: "fix"}, writerContext),
        type: commit.type === "build" ? "Build System" : "Other Changes",
      };
    },
  }}, {...context, commits});
}
