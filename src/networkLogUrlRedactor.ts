const SCHEME_AUTHORITY = /^[a-zA-Z][a-zA-Z0-9+.-]*:\/\//;

// Sensitive query and fragment parameter names masked by default when not
// already removed by propsToIgnore.
const DEFAULT_SENSITIVE_URL_PARAMS = new Set([
  'token',
  'access_token',
  'id_token',
  'refresh_token',
  'api_key',
  'apikey',
  'password',
  'secret',
  'jwt',
  'x-amz-security-token',
  'x-amz-signature',
  'sig',
]);

type ParamRedactionOptions = {
  props: Set<string>;
  maskSensitive: boolean;
  redactedValue: string;
};

function decodeParamName(raw: string): string {
  try {
    return decodeURIComponent(raw.replace(/\+/g, ' '));
  } catch (e) {
    return raw;
  }
}

function parseBracketSegments(name: string): string[] {
  if (name.indexOf('[') === -1) {
    return [];
  }
  const segments: string[] = [];
  for (const part of name.split(/[[\]]+/)) {
    if (part.length > 0) {
      segments.push(part);
    }
  }
  return segments;
}

function matchesIgnoredProp(decodedLower: string, props: Set<string>): boolean {
  if (props.has(decodedLower)) {
    return true;
  }
  const segments = parseBracketSegments(decodedLower);
  if (segments.length === 0) {
    return false;
  }
  if (props.has(segments.join('.'))) {
    return true;
  }
  return segments.some((segment) => props.has(segment));
}

function matchesDefaultSensitiveParam(decodedLower: string): boolean {
  if (DEFAULT_SENSITIVE_URL_PARAMS.has(decodedLower)) {
    return true;
  }
  const segments = parseBracketSegments(decodedLower);
  if (segments.length === 0) {
    return false;
  }
  const leaf = segments[segments.length - 1];
  return leaf !== undefined && DEFAULT_SENSITIVE_URL_PARAMS.has(leaf);
}

function redactParamList(
  query: string,
  options: ParamRedactionOptions
): string | null {
  const kept: string[] = [];
  let changed = false;
  for (const part of query.split('&')) {
    const separator = part.indexOf('=');
    const rawName = separator === -1 ? part : part.slice(0, separator);
    if (rawName) {
      const decoded = decodeParamName(rawName).toLowerCase();
      if (matchesIgnoredProp(decoded, options.props)) {
        changed = true;
        continue;
      }
      if (
        options.maskSensitive &&
        separator !== -1 &&
        matchesDefaultSensitiveParam(decoded)
      ) {
        kept.push(rawName + '=' + options.redactedValue);
        changed = true;
        continue;
      }
    }
    kept.push(part);
  }
  return changed ? kept.join('&') : null;
}

const AUTHORITY_DELIMITER = /[/?#]/;

function findAuthorityStart(url: string): number {
  const schemeMatch = SCHEME_AUTHORITY.exec(url);
  if (schemeMatch) {
    return schemeMatch[0].length;
  }
  if (url.startsWith('//')) {
    return 2;
  }
  return -1;
}

/**
 * Replaces credentials in the URL authority (`https://user:pass@host`) with
 * `***`, leaving `@` in the path, query or fragment untouched.
 */
export function stripUrlUserinfo(url: string): string {
  const authorityStart = findAuthorityStart(url);
  if (authorityStart === -1) {
    return url;
  }
  const rest = url.slice(authorityStart);
  const delimiterMatch = AUTHORITY_DELIMITER.exec(rest);
  const authority = delimiterMatch ? rest.slice(0, delimiterMatch.index) : rest;
  const atIndex = authority.lastIndexOf('@');
  if (atIndex === -1) {
    return url;
  }
  return (
    url.slice(0, authorityStart) + '***' + url.slice(authorityStart + atIndex)
  );
}

function redactFragment(
  fragment: string,
  options: { props: Set<string>; redactedValue: string }
): string {
  const body = fragment.slice(1);
  const queryStart = body.indexOf('?');
  if (queryStart !== -1) {
    const redacted = redactParamList(body.slice(queryStart + 1), {
      props: options.props,
      maskSensitive: true,
      redactedValue: options.redactedValue,
    });
    if (redacted === null) {
      return fragment;
    }
    return '#' + body.slice(0, queryStart) + (redacted ? '?' + redacted : '');
  }
  if (body.indexOf('=') === -1) {
    return fragment;
  }
  const redacted = redactParamList(body, {
    props: options.props,
    maskSensitive: true,
    redactedValue: options.redactedValue,
  });
  if (redacted === null) {
    return fragment;
  }
  return redacted ? '#' + redacted : '';
}

export function redactFormParams(
  query: string,
  props: Set<string>
): string | null {
  return redactParamList(query, {
    props,
    maskSensitive: false,
    redactedValue: '',
  });
}

export function redactUrlString(
  url: string,
  options: { props: Set<string>; redactedValue: string }
): string {
  const cleaned = stripUrlUserinfo(url);
  const hashStart = cleaned.indexOf('#');
  const beforeHash = hashStart === -1 ? cleaned : cleaned.slice(0, hashStart);
  const rawFragment = hashStart === -1 ? '' : cleaned.slice(hashStart);

  const queryStart = beforeHash.indexOf('?');
  const base = queryStart === -1 ? beforeHash : beforeHash.slice(0, queryStart);
  let queryOut = '';
  if (queryStart !== -1) {
    const rawQuery = beforeHash.slice(queryStart + 1);
    const redacted = redactParamList(rawQuery, {
      props: options.props,
      maskSensitive: true,
      redactedValue: options.redactedValue,
    });
    if (redacted === null) {
      queryOut = '?' + rawQuery;
    } else if (redacted) {
      queryOut = '?' + redacted;
    }
  }

  const fragmentOut = rawFragment ? redactFragment(rawFragment, options) : '';
  return base + queryOut + fragmentOut;
}
