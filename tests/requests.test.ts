import { readdirSync, readFileSync } from 'node:fs';
import { describe, expect, it } from 'vitest';

// A wifiOnly transfer is held to allowed connections only where its requests are made, so these
// check that no native code makes a request around those places.
const read = (dir: string) =>
  readdirSync(new URL(`../${dir}`, import.meta.url)).map((name) => ({
    name,
    text: readFileSync(new URL(`../${dir}/${name}`, import.meta.url), 'utf8'),
  }));

describe('where requests are made', () => {
  it('on iOS, every URLRequest is made by Requests.make, which sets the network limit', () => {
    const files = [...read('ios/Sources/BackgroundTransferCore'), ...read('ios/Sources/BackgroundTransferPlugin')];
    const making = files.filter((f) => /URLRequest\(url:/.test(f.text)).map((f) => f.name);
    expect(making).toEqual(['Requests.swift']);
    expect(
      readFileSync(new URL('../ios/Sources/BackgroundTransferCore/Requests.swift', import.meta.url), 'utf8').match(
        /URLRequest\(url:/g,
      ),
    ).toHaveLength(1);
  });

  it('on Android, every connection opens through Progress.open (Runner picks the network there)', () => {
    const files = read('android/src/main/java/io/github/sandman92/backgroundtransfer');
    const opening = files
      .filter((f) => /\.openConnection\(/.test(f.text))
      .map((f) => f.name)
      .sort();
    expect(opening).toEqual(['DeviceConnections.java', 'Http.java', 'Progress.java', 'Runner.java']);
  });
});
