import { readStreamHead } from '../networkLogStreamHead';

const g = global as { TextDecoder?: unknown };
const originalDecoder = g.TextDecoder;

beforeAll(() => {
  g.TextDecoder = require('util').TextDecoder;
});

afterAll(() => {
  g.TextDecoder = originalDecoder;
});

// A body stream of the given chunks; endless when `forever` is set.
function stream(chunks: string[], forever = false) {
  const reader = {
    reads: 0,
    cancel: jest.fn(() => Promise.resolve()),
    read() {
      const chunk = forever
        ? chunks[this.reads % chunks.length]
        : chunks[this.reads];
      this.reads++;
      if (chunk === undefined) {
        return Promise.resolve({ done: true });
      }
      return Promise.resolve({
        done: false,
        value: new (require('util').TextEncoder)().encode(chunk),
      });
    },
  };
  return { body: { getReader: () => reader }, reader };
}

describe('readStreamHead', () => {
  it('reads a short body to its end', async () => {
    const { body, reader } = stream(['{"a":', '"ü"}']);
    await expect(readStreamHead(body, 1000)).resolves.toEqual({
      text: '{"a":"ü"}',
      complete: true,
    });
    expect(reader.cancel).not.toHaveBeenCalled();
  });

  it('stops an endless body at the limit and cancels the rest', async () => {
    const { body, reader } = stream(['x'.repeat(4096)], true);
    const head = await readStreamHead(body, 10000);
    expect(head).toEqual({ text: 'x'.repeat(10000), complete: false });
    expect(reader.cancel).toHaveBeenCalledTimes(1);
    expect(reader.reads).toBe(3);
  });

  it('is null for bodies that are no stream', () => {
    expect(readStreamHead(undefined, 10)).toBeNull();
    expect(readStreamHead({}, 10)).toBeNull();
  });
});
