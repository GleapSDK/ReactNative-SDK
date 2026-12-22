// Masked in every URL query and fragment, also as the last part of a bracketed
// name (`user[password]`). An empty value stays empty.
const SENSITIVE_URL_PARAMS = [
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
];

function decodeParamName(raw: string): string {
  try {
    return decodeURIComponent(raw.replace(/\+/g, ' ')).toLowerCase();
  } catch (e) {
    return raw.toLowerCase();
  }
}

// `user[password]` → ['user', 'password']; a plain name → [name].
function nameSegments(name: string): string[] {
  return name.split(/[[\]]+/).filter((segment) => segment.length > 0);
}

function isIgnored(name: string, props: Set<string>): boolean {
  if (props.has(name)) {
    return true;
  }
  const segments = nameSegments(name);
  return (
    segments.length > 1 &&
    (props.has(segments.join('.')) ||
      segments.some((segment) => props.has(segment)))
  );
}

function isSensitive(name: string): boolean {
  const segments = nameSegments(name);
  return SENSITIVE_URL_PARAMS.indexOf(segments[segments.length - 1]) !== -1;
}

type ParamRules = { props: Set<string>; mask: string | null };

/**
 * `a=1&b=2`: removes params named in props; with a mask, also replaces the
 * values of sensitive params. Returns null when nothing changed.
 */

function redactParams(params: string, rules: ParamRules): string | null {
  const { props, mask } = rules;
  let changed = false;
  const kept: string[] = [];
  for (const part of params.split('&')) {
    const separator = part.indexOf('=');
    const rawName = separator === -1 ? part : part.slice(0, separator);
    const name = rawName ? decodeParamName(rawName) : '';
    if (name && isIgnored(name, props)) {
      changed = true;
    } else if (
      mask !== null &&
      name &&
      separator !== -1 &&
      separator < part.length - 1 &&
      isSensitive(name)
    ) {
      kept.push(rawName + '=' + mask);
      changed = true;
    } else {
      kept.push(part);
    }
  }
  return changed ? kept.join('&') : null;
}

/** Form bodies (`application/x-www-form-urlencoded`): removes ignored params. */
export function redactFormParams(
  body: string,
  props: Set<string>
): string | null {
  return redactParams(body, { props, mask: null });
}

// Query (`?…`) or fragment (`#…`, `#a=1`, `#/route?a=1`) with its prefix.
function redactUrlPart(part: string, rules: ParamRules): string {
  const start = part.indexOf('#') === 0 ? part.indexOf('?') + 1 || 1 : 1;
  const params = part.slice(start);
  if (params.indexOf('=') === -1) {
    return part;
  }
  const redacted = redactParams(params, rules);
  if (redacted === null) {
    return part;
  }
  return redacted || start > 1 ? part.slice(0, start) + redacted : '';
}

/**
 * Masks credentials in a URL: userinfo becomes `***@`, sensitive query and
 * fragment params are masked, params named in props are removed.
 */
export function redactUrlString(
  url: string,
  options: { props: Set<string>; redactedValue: string }
): string {
  const hashStart = url.indexOf('#');
  const fragment = hashStart === -1 ? '' : url.slice(hashStart);
  const beforeHash = hashStart === -1 ? url : url.slice(0, hashStart);
  const queryStart = beforeHash.indexOf('?');
  const query = queryStart === -1 ? '' : beforeHash.slice(queryStart);
  let base = queryStart === -1 ? beforeHash : beforeHash.slice(0, queryStart);

  // Userinfo: the last `@` between `scheme://` (or `//`) and the path.
  const authority = /^(?:[a-zA-Z][a-zA-Z0-9+.-]*:)?\/\/([^/]*)/.exec(base);
  if (authority) {
    const at = authority[1].lastIndexOf('@');
    if (at !== -1) {
      const hostStart = authority[0].length - authority[1].length;
      base = base.slice(0, hostStart) + '***' + base.slice(hostStart + at);
    }
  }

  const rules = { props: options.props, mask: options.redactedValue };
  return (
    base +
    (query ? redactUrlPart(query, rules) : '') +
    (fragment ? redactUrlPart(fragment, rules) : '')
  );
}
