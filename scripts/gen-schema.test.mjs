import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { generateAll, mapJavaTypeToJsonSchema, mapJavaTypeToTs, parseJavaFile, REPO_ROOT } from './gen-schema.mjs';

test('gen-schema --check passes against current repo Java sources', () => {
  const out = execFileSync(process.execPath, [path.join(REPO_ROOT, 'scripts/gen-schema.mjs'), '--check'], {
    cwd: REPO_ROOT,
    encoding: 'utf8',
  });
  assert.match(out, /校验通过/);
});

test('parseJavaFile extracts record fields, @Param metadata, @JsonProperty and enum wire values', () => {
  const java = `
    package com.pilot.demo;
    import java.util.List;
    import java.util.Optional;
    public enum Status {
      OK("ok"), FAIL("fail");
      private final String wire;
      Status(String wire) { this.wire = wire; }
    }
    public record DemoReq(
      @Param(required = true, desc = "名称") String title,
      @Param(required = false, min = 1, max = 10, name = "page_size") Integer pageSize,
      @Param(required = false, enumValues = {"a", "b"}) String mode,
      Optional<List<String>> tags,
      @JsonProperty("created_at") String createdAt
    ) {}
  `;
  const defs = parseJavaFile(java, '/tmp/DemoReq.java');
  const enumDef = defs.find(d => d.kind === 'enum');
  assert.deepEqual(enumDef.entries.map(e => e.wireValue), ['ok', 'fail']);

  const rec = defs.find(d => d.kind === 'record');
  assert.deepEqual(rec.fields.map(f => f.name), ['title', 'page_size', 'mode', 'tags', 'created_at']);
  assert.equal(rec.fields[1].meta.min, 1);
  assert.equal(rec.fields[1].meta.max, 10);
  assert.deepEqual(rec.fields[2].meta.enumValues, ['a', 'b']);
});

test('generated events schema covers every EventType constant and valid JSON Schema', () => {
  const outputs = generateAll(REPO_ROOT);
  const schema = JSON.parse(outputs['schema/events.schema.json']);
  assert.equal(schema.$schema, 'https://json-schema.org/draft/2020-12/schema');
  assert.ok(Array.isArray(schema.properties.type.enum));
  assert.ok(schema.properties.type.enum.includes('assistant.block'));
  assert.ok(schema.properties.type.enum.includes('assistant.block.preview'));
  assert.ok(schema.properties.type.enum.includes('run.ended'));
  assert.equal(schema.oneOf.length, schema.properties.type.enum.length);
  assert.ok(schema.$defs.AssistantBlockEvent);
  assert.ok(schema.$defs.RunStarted);
  assert.equal(schema.$defs.RunStarted.properties.attachments.items.$ref, '#/$defs/Attachment');
});

test('mutating a Java record immediately propagates into generated TS and JSON Schema', () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'pilot-gen-schema-'));
  try {
    fs.mkdirSync(path.join(tmp, 'config'), { recursive: true });
    fs.mkdirSync(path.join(tmp, 'pilot-core/src/main/java/com/pilot/core/event'), { recursive: true });
    fs.mkdirSync(path.join(tmp, 'pilot-core/src/main/java/com/pilot/core/message'), { recursive: true });
    fs.writeFileSync(
      path.join(tmp, 'pilot-core/src/main/java/com/pilot/core/event/EventType.java'),
      'package com.pilot.core.event;\npublic enum EventType { RUN_STARTED("run.started"); EventType(String w) {} public boolean ephemeral() { return false; } }\n'
    );
    fs.writeFileSync(
      path.join(tmp, 'pilot-core/src/main/java/com/pilot/core/event/RunStarted.java'),
      'package com.pilot.core.event;\npublic record RunStarted(String input, int newlyAddedField) {}\n'
    );
    fs.writeFileSync(
      path.join(tmp, 'config/schema-types.json'),
      JSON.stringify({ version: 1, types: [{ ts: 'RunStarted', java: 'RunStarted.java / RunStarted' }] })
    );
    const out = generateAll(tmp);
    assert.match(out['pilot-web/frontend/src/types/generated/server.generated.ts'], /newlyAddedField:\s*number;/);
    const jsonSchema = JSON.parse(out['schema/events.schema.json']);
    assert.equal(jsonSchema.$defs.RunStarted.properties.newlyAddedField.type, 'integer');
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

test('type mappers handle nested generics consistently', () => {
  const dummyDef = { file: 'Dummy.java', pkg: 'com.pilot', imports: new Map() };
  const dummyIndex = { javaKeyToTs: new Map(), bySimpleName: new Map(), allDefs: new Map() };
  assert.equal(mapJavaTypeToTs('List<Map<String, Integer>>', dummyDef, dummyIndex), '(Record<string, number>)[]');
  assert.deepEqual(mapJavaTypeToJsonSchema('List<String>', dummyDef, dummyIndex), {
    type: 'array',
    items: { type: 'string' },
  });
});

test('P5 multi-language outputs (OpenAPI, Mobile Kotlin, TS SDK, Python SDK) are coherent', () => {
  const outputs = generateAll(REPO_ROOT);
  const openapi = JSON.parse(outputs['schema/openapi.json']);
  assert.equal(openapi.openapi, '3.1.0');
  assert.ok(Object.keys(openapi.paths).length >= 200);
  assert.ok(openapi.paths['/api/rpc']?.post);

  const kotlin = outputs['pilot-mobile/transport/src/main/kotlin/com/pilot/mobile/transport/generated/WireTypes.generated.kt'];
  assert.match(kotlin, /const val ASSISTANT_BLOCK: String = "assistant\.block"/);
  assert.match(kotlin, /data class WireRpcRequest/);

  const tsSdk = outputs['sdk/ts/pilot-client.generated.ts'];
  assert.match(tsSdk, /export class PilotClient/);
  assert.match(tsSdk, /'assistant\.block'/);

  const pySdk = outputs['sdk/python/pilot_client_generated.py'];
  assert.match(pySdk, /class PilotClient:/);
  assert.match(pySdk, /"ASSISTANT_BLOCK": "assistant\.block"/);
});
