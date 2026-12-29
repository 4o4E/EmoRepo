import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import {
  ProtocolError,
  decodePackIndex,
  encodePackIndex,
  encodeRootIndex,
  inspectImageContent,
  resolveProtocolConflict,
} from "../src/protocol.js";
import { EmoticonRepository } from "../src/repository.js";

const SAMPLE_PNG = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0x00, 0x01]);
const SAMPLE_GIF = Buffer.from("GIF89a\x01\x00\x01\x00\x00\x00\x00;", "binary");
const SAMPLE_JPG = Buffer.from([0xff, 0xd8, 0xff, 0xe0, 0x00, 0x10]);
const SAMPLE_WEBP = Buffer.concat([Buffer.from("RIFF"), Buffer.from([0x04, 0, 0, 0]), Buffer.from("WEBP"), Buffer.from("VP8 ")]);

test("inspectImageContent 识别 png/gif/jpg/webp 并拒绝非图片字节", () => {
  assert.equal(inspectImageContent(SAMPLE_PNG).extension, "png");
  assert.equal(inspectImageContent(SAMPLE_GIF).extension, "gif");
  assert.equal(inspectImageContent(SAMPLE_JPG).extension, "jpg");
  assert.equal(inspectImageContent(SAMPLE_WEBP).extension, "webp");
  assert.throws(() => inspectImageContent(Buffer.from("plain text")), ProtocolError);
});

test("EmoticonRepository 默认包不存在时 fast-fail，存在时首行插入并识别重复", () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "qqbot-repo-"));
  fs.writeFileSync(path.join(dir, "index.jsonl"), encodeRootIndex([{ name: "inbox", collapsed: false }]));
  fs.mkdirSync(path.join(dir, "inbox"));
  fs.writeFileSync(path.join(dir, "inbox", "index.jsonl"), "");

  let tick = 1775000000000;
  const repo = new EmoticonRepository(dir, { now: () => (tick += 1) });

  assert.throws(() => repo.validateRepository("missing"), ProtocolError);

  const first = repo.importImages("inbox", [SAMPLE_PNG, SAMPLE_GIF]);
  assert.equal(first[0].status, "added");
  assert.equal(first[1].status, "added");

  const records = decodePackIndex(fs.readFileSync(path.join(dir, "inbox", "index.jsonl"), "utf8"));
  assert.equal(records.length, 2);
  assert.equal(records[0].ext, "png");
  assert.equal(records[1].ext, "gif");

  const dup = repo.importImages("inbox", [SAMPLE_PNG]);
  assert.equal(dup[0].status, "duplicate");

  fs.rmSync(dir, { recursive: true, force: true });
});

test("resolveProtocolConflict 自动合并包内 index.jsonl 并发新增并拒绝同路径不同图片字节", () => {
  const recA = { name: `${"a".repeat(32)}.png`, md5: "a".repeat(32), ext: "png", time: 100, icon: true };
  const recB = { name: `${"b".repeat(32)}.gif`, md5: "b".repeat(32), ext: "gif", time: 200, icon: false };
  const recC = { name: `${"c".repeat(32)}.jpg`, md5: "c".repeat(32), ext: "jpg", time: 300, icon: false };

  const base = Buffer.from(encodePackIndex([recA]), "utf8");
  const local = Buffer.from(encodePackIndex([recB, recA]), "utf8");
  const remote = Buffer.from(encodePackIndex([recC, recA]), "utf8");

  const merged = resolveProtocolConflict("inbox/index.jsonl", base, local, remote);
  const decoded = decodePackIndex(merged.content.toString("utf8"));
  assert.deepEqual(
    decoded.map((r) => r.md5),
    [recB.md5, recC.md5, recA.md5],
  );
  assert.equal(decoded.filter((r) => r.icon).length, 1);

  assert.throws(
    () => resolveProtocolConflict("inbox/same.png", null, SAMPLE_PNG, Buffer.concat([SAMPLE_PNG, Buffer.from([1])])),
    ProtocolError,
  );
});
