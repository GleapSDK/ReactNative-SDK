type SerializationState = {
  chunks: string[];
  length: number;
  limit: number;
  truncated: boolean;
  seen: Set<object>;
};

function utf8Length(text: string): number {
  let bytes = 0;
  for (let i = 0; i < text.length; i++) {
    const code = text.charCodeAt(i);
    if (code < 0x80) {
      bytes += 1;
    } else if (code < 0x800) {
      bytes += 2;
    } else if (code >= 0xd800 && code <= 0xdbff && i + 1 < text.length) {
      const next = text.charCodeAt(i + 1);
      if (next >= 0xdc00 && next <= 0xdfff) {
        bytes += 4;
        i++;
      } else {
        bytes += 3;
      }
    } else {
      bytes += 3;
    }
  }
  return bytes;
}

function safePrefix(text: string, limit: number): string {
  let end = Math.min(text.length, limit);
  if (end > 0) {
    const last = text.charCodeAt(end - 1);
    if (last >= 0xd800 && last <= 0xdbff) {
      end -= 1;
    }
  }
  return text.slice(0, end);
}

export function capBodyText(text: string, limit: number): string {
  if (text.length <= limit) {
    return text;
  }
  return (
    safePrefix(text, limit) + '\n… [truncated, ' + utf8Length(text) + ' bytes]'
  );
}

function unwrapToJson(value: object): unknown {
  if (value instanceof Date) {
    return value.toISOString();
  }
  const descriptor = Object.getOwnPropertyDescriptor(value, 'toJSON');
  if (descriptor && typeof descriptor.value === 'function') {
    return descriptor.value.call(value);
  }
  return value;
}

function appendChunk(state: SerializationState, text: string): void {
  state.chunks.push(text);
  state.length += text.length;
  if (state.length > state.limit) {
    state.truncated = true;
  }
}

function appendString(state: SerializationState, text: string): void {
  const remaining = state.limit - state.length;
  if (text.length > remaining + 2) {
    const slice = text.slice(0, Math.max(0, remaining + 2));
    appendChunk(state, JSON.stringify(slice));
    state.truncated = true;
    return;
  }
  appendChunk(state, JSON.stringify(text));
}

function isSkippedProperty(value: unknown): boolean {
  return (
    value === undefined ||
    typeof value === 'function' ||
    typeof value === 'symbol'
  );
}

function writeArray(value: unknown[], state: SerializationState): void {
  if (state.seen.has(value)) {
    throw new TypeError('Circular reference');
  }
  state.seen.add(value);
  appendChunk(state, '[');
  for (let i = 0; i < value.length && !state.truncated; i++) {
    if (i > 0) {
      appendChunk(state, ',');
    }
    const item = value[i];
    if (isSkippedProperty(item)) {
      appendChunk(state, 'null');
    } else {
      writeValue(item, state);
    }
  }
  state.seen.delete(value);
  if (!state.truncated) {
    appendChunk(state, ']');
  }
}

function writeObject(value: object, state: SerializationState): void {
  if (state.seen.has(value)) {
    throw new TypeError('Circular reference');
  }
  state.seen.add(value);
  appendChunk(state, '{');
  let first = true;
  for (const entry of Object.entries(value)) {
    if (state.truncated) {
      break;
    }
    const key = entry[0];
    const prop = entry[1];
    if (isSkippedProperty(prop)) {
      continue;
    }
    if (!first) {
      appendChunk(state, ',');
    }
    first = false;
    appendString(state, key);
    if (state.truncated) {
      break;
    }
    appendChunk(state, ':');
    writeValue(prop, state);
  }
  state.seen.delete(value);
  if (!state.truncated) {
    appendChunk(state, '}');
  }
}

function writeValue(raw: unknown, state: SerializationState): void {
  if (state.truncated) {
    return;
  }
  let value = raw;
  if (value !== null && typeof value === 'object') {
    value = unwrapToJson(value);
  }
  if (value === null || value === undefined) {
    appendChunk(state, 'null');
    return;
  }
  if (typeof value === 'boolean') {
    appendChunk(state, value ? 'true' : 'false');
    return;
  }
  if (typeof value === 'number') {
    appendChunk(state, Number.isFinite(value) ? String(value) : 'null');
    return;
  }
  if (typeof value === 'string') {
    appendString(state, value);
    return;
  }
  if (Array.isArray(value)) {
    writeArray(value, state);
    return;
  }
  if (typeof value === 'object') {
    writeObject(value, state);
    return;
  }
  appendChunk(state, 'null');
}

/**
 * Serializes a JSON value up to `limit` characters, aborting traversal as soon
 * as the budget is exceeded. Returns null when the value is undefined or
 * cannot be serialized (e.g. circular references).
 */
export function stringifyCappedJson(
  value: unknown,
  limit: number
): string | null {
  if (isSkippedProperty(value)) {
    return null;
  }
  const state: SerializationState = {
    chunks: [],
    length: 0,
    limit,
    truncated: false,
    seen: new Set(),
  };
  try {
    writeValue(value, state);
  } catch (e) {
    return null;
  }
  const joined = state.chunks.join('');
  if (!state.truncated && joined.length <= limit) {
    return joined;
  }
  return safePrefix(joined, limit) + '\n… [truncated, >' + limit + ' bytes]';
}
