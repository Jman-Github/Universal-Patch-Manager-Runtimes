import {execFileSync} from "node:child_process";
import {generateNotes} from "./runtime-commits.mjs";
import {analysis, selectedRuntimes} from "./runtime-release-config.mjs";

const [runtime, gitTag, repositoryUrl] = process.argv.slice(2);
const prefix = runtime + "-v";
if (!runtime || !gitTag?.startsWith(prefix) || !gitTag.slice(prefix.length) || !repositoryUrl) {
  throw new Error("Usage: bootstrap-runtime-notes.mjs <runtime> <tag> <repository-url>");
}
selectedRuntimes(runtime);

const cwd = process.cwd();
const git = args => execFileSync("git", args, {cwd, encoding: "utf8", maxBuffer: 32 * 1024 * 1024});
const gitHead = git(["rev-parse", "HEAD"]).trim();
const fields = git(["log", "-z", "--format=%H%x00%B", gitHead]).split("\0");
fields.pop();
const commits = [];
for (let index = 0; index < fields.length; index += 2) {
  commits.push({hash: fields[index], message: fields[index + 1].trim()});
}

process.stdout.write(await generateNotes({runtime, analysis}, {
  cwd,
  commits,
  options: {repositoryUrl},
  lastRelease: {},
  nextRelease: {gitHead, gitTag, version: gitTag.slice(prefix.length)},
}));
