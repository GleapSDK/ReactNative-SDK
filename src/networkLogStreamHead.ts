type StreamReader = {
  read(): Promise<{ done: boolean; value?: unknown }>;
  cancel(reason?: unknown): Promise<void>;
};

type Utf8Decoder = new (label: string) => {
  decode(bytes?: Uint8Array, options?: { stream: boolean }): string;
};

export type StreamHead = { text: string; complete: boolean };

function getReader(body: unknown): StreamReader | null {
  if (
    body &&
    typeof body === 'object' &&
    'getReader' in body &&
    typeof body.getReader === 'function'
  ) {
    return body.getReader();
  }
  return null;
}

/**
 * Reads at most `limit` bytes of a fetch body stream (expo/fetch, which
 * replaces the global fetch in Expo apps, streams from native) and cancels
 * the rest, so a large or endless body is never buffered. Null when the body
 * is no stream; rejects when it cannot be decoded.
 */
export function readStreamHead(
  body: unknown,
  limit: number
): Promise<StreamHead> | null {
  const reader = getReader(body);
  if (!reader) {
    return null;
  }
  const scope: { TextDecoder?: Utf8Decoder } = global;
  const Decoder = scope.TextDecoder;
  if (typeof Decoder !== 'function') {
    // An unread clone would buffer everything the app reads.
    reader.cancel().catch(() => {});
    return Promise.reject(new Error('No TextDecoder'));
  }
  const decoder = new Decoder('utf-8');
  let text = '';
  let bytes = 0;
  const next = (): Promise<StreamHead> =>
    reader.read().then(({ done, value }) => {
      if (done) {
        return { text: text + decoder.decode(), complete: true };
      }
      if (!(value instanceof Uint8Array)) {
        return next();
      }
      const take = value.subarray(0, Math.max(0, limit - bytes));
      bytes += take.byteLength;
      text += decoder.decode(take, { stream: true });
      if (take.byteLength < value.byteLength || bytes >= limit) {
        reader.cancel().catch(() => {});
        return { text, complete: false };
      }
      return next();
    });
  return next();
}
