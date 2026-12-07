import { type ChildProcess, spawn } from 'node:child_process';
import { once } from 'node:events';
import http from 'node:http';
import type { AddressInfo } from 'node:net';
import { fileURLToPath } from 'node:url';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';

const harness = fileURLToPath(new URL('../test-servers/harness.mjs', import.meta.url));

/** A server on a free port that answers 200 and records the paths it was asked for. */
async function recorder() {
  const paths: string[] = [];
  const server = http.createServer((req, res) => {
    paths.push(req.url ?? '');
    res.end('ok');
  });
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  return { server, paths, port: (server.address() as AddressInfo).port };
}

async function freePort() {
  const server = http.createServer().listen(0, '127.0.0.1');
  await once(server, 'listening');
  const { port } = server.address() as AddressInfo;
  server.close();
  await once(server, 'close');
  return port;
}

/** Sends `target` as the request line's target, unchanged, and resolves to the status code. */
function get(port: number, target: string) {
  return new Promise<number>((resolve, reject) => {
    http
      .get({ host: '127.0.0.1', port, path: target, agent: false }, (res) => {
        res.resume();
        resolve(res.statusCode ?? 0);
      })
      .on('error', reject);
  });
}

describe('the harness proxy', () => {
  let upstream: Awaited<ReturnType<typeof recorder>>;
  let elsewhere: Awaited<ReturnType<typeof recorder>>;
  let child: ChildProcess;
  let s3Port: number;

  beforeAll(async () => {
    upstream = await recorder();
    elsewhere = await recorder();
    s3Port = await freePort();
    child = spawn(process.execPath, [harness], {
      env: {
        PATH: process.env.PATH,
        S3_UPSTREAM: `http://127.0.0.1:${upstream.port}`,
        AZURE_UPSTREAM: `http://127.0.0.1:${upstream.port}`,
        CONTROL_PORT: String(await freePort()),
        S3_PORT: String(s3Port),
        AZURE_PORT: String(await freePort()),
      },
      stdio: ['ignore', 'pipe', 'inherit'],
    });
    await once(child.stdout!, 'data');
  });

  afterAll(() => {
    child?.kill();
    upstream?.server.close();
    elsewhere?.server.close();
  });

  it('forwards a path to its upstream', async () => {
    expect(await get(s3Port, '/uploads/a.bin?partNumber=1')).toBe(200);
    expect(upstream.paths).toContain('/uploads/a.bin?partNumber=1');
  });

  it('keeps a path that looks like a host on its upstream', async () => {
    expect(await get(s3Port, `//127.0.0.1:${elsewhere.port}/x`)).toBe(200);
    expect(upstream.paths).toContain(`//127.0.0.1:${elsewhere.port}/x`);
    expect(elsewhere.paths).toEqual([]);
  });

  it('refuses an absolute URL instead of fetching it', async () => {
    expect(await get(s3Port, `http://127.0.0.1:${elsewhere.port}/x`)).toBe(400);
    expect(elsewhere.paths).toEqual([]);
  });
});
