import {
  BODY_NOT_CAPTURED,
  REDACTED_VALUE,
  compileNetworkLogRedaction,
  mergeNetworkLogLists,
  redactNetworkLogs,
} from '../networkLogSanitizer';
import type { NetworkLogEntry } from '../networkLogSanitizer';

const entry = (overrides: Partial<NetworkLogEntry> = {}): NetworkLogEntry => ({
  date: '2026-09-27T10:00:00.123Z',
  type: 'POST',
  url: 'https://api.example.com/login',
  duration: 12,
  success: true,
  request: { headers: {}, payload: '' },
  response: { status: 200, statusText: 'OK', headers: {}, responseText: '' },
  ...overrides,
});

const redactOne = (
  item: NetworkLogEntry,
  propsToIgnore: string[] = [],
  blacklist: string[] = []
): NetworkLogEntry => {
  const result = redactNetworkLogs([item], { propsToIgnore, blacklist });
  expect(result).toHaveLength(1);
  return result[0] as NetworkLogEntry;
};

describe('blacklist', () => {
  it('always drops gleap.io and gleap.ai requests', () => {
    const result = redactNetworkLogs(
      [
        entry({ url: 'https://api.gleap.io/v3/session' }),
        entry({ url: 'https://ws.gleap.ai/' }),
        entry({ url: 'https://api.example.com/items' }),
      ],
      {}
    );
    expect(result.map((item) => item.url)).toEqual([
      'https://api.example.com/items',
    ]);
  });

  it('drops urls containing a configured entry', () => {
    const result = redactNetworkLogs(
      [
        entry({ url: 'https://analytics.example.com/track' }),
        entry({ url: 'https://api.example.com/items' }),
      ],
      { blacklist: ['analytics.example'] }
    );
    expect(result.map((item) => item.url)).toEqual([
      'https://api.example.com/items',
    ]);
  });

  it('ignores empty entries instead of dropping every request', () => {
    const result = redactNetworkLogs([entry()], { blacklist: ['', '   '] });
    expect(result).toHaveLength(1);
  });

  it('matches default and configured blacklist entries case-insensitively', () => {
    const result = redactNetworkLogs(
      [
        entry({ url: 'https://API.GLEAP.IO/v3/session' }),
        entry({ url: 'https://WS.GLEAP.AI/socket' }),
        entry({ url: 'https://Analytics.Example.com/track' }),
        entry({ url: 'https://billing.example.com/pay' }),
        entry({ url: 'https://api.example.com/items' }),
      ],
      { blacklist: ['analytics.example', 'BILLING.EXAMPLE'] }
    );
    expect(result.map((item) => item.url)).toEqual([
      'https://api.example.com/items',
    ]);
  });
});

describe('headers', () => {
  it('removes headers named like a prop, case-insensitively, in request and response', () => {
    const result = redactOne(
      entry({
        request: {
          headers: { 'X-Api-Key': 'secret', 'Accept': 'application/json' },
          payload: '',
        },
        response: {
          status: 200,
          headers: { 'x-api-key': 'secret', 'Content-Type': 'text/plain' },
          responseText: 'ok',
        },
      }),
      ['X-API-KEY']
    );
    expect(result.request?.headers).toEqual({ Accept: 'application/json' });
    expect(result.response?.headers).toEqual({ 'Content-Type': 'text/plain' });
  });

  it('always masks credential headers and keeps their keys', () => {
    const result = redactOne(
      entry({
        request: {
          headers: {
            'Authorization': 'Bearer abc',
            'PROXY-AUTHORIZATION': 'Basic xyz',
            'cookie': 'session=1',
            'Accept': 'application/json',
          },
          payload: '',
        },
        response: {
          status: 200,
          headers: { 'Set-Cookie': 'session=2' },
          responseText: '',
        },
      })
    );
    expect(result.request?.headers).toEqual({
      'Authorization': REDACTED_VALUE,
      'PROXY-AUTHORIZATION': REDACTED_VALUE,
      'cookie': REDACTED_VALUE,
      'Accept': 'application/json',
    });
    expect(result.response?.headers).toEqual({ 'Set-Cookie': REDACTED_VALUE });
  });

  it('removes a credential header entirely when it is a prop', () => {
    const result = redactOne(
      entry({
        request: { headers: { Authorization: 'Bearer abc' }, payload: '' },
      }),
      ['authorization']
    );
    expect(result.request?.headers).toEqual({});
  });

  it('always masks expanded default sensitive headers case-insensitively', () => {
    const result = redactOne(
      entry({
        request: {
          headers: {
            'X-Api-Key': 'k1',
            'api-key': 'k2',
            'X-Auth-Token': 't1',
            'X-Access-Token': 't2',
            'X-Csrf-Token': 't3',
            'X-Xsrf-Token': 't4',
            'X-Session-Token': 't5',
            'X-Amz-Security-Token': 't6',
            'Api-Token': 't7',
            'Gleap-Hash': 'h1',
            'Gleap-Grant': 'g1',
            'X-File-Session': 'f1',
            'Accept': 'application/json',
          },
          payload: '',
        },
        response: {
          status: 200,
          headers: {
            'x-session-token': 'rt1',
            'Content-Type': 'application/json',
          },
          responseText: '',
        },
      })
    );
    expect(result.request?.headers).toEqual({
      'X-Api-Key': REDACTED_VALUE,
      'api-key': REDACTED_VALUE,
      'X-Auth-Token': REDACTED_VALUE,
      'X-Access-Token': REDACTED_VALUE,
      'X-Csrf-Token': REDACTED_VALUE,
      'X-Xsrf-Token': REDACTED_VALUE,
      'X-Session-Token': REDACTED_VALUE,
      'X-Amz-Security-Token': REDACTED_VALUE,
      'Api-Token': REDACTED_VALUE,
      'Gleap-Hash': REDACTED_VALUE,
      'Gleap-Grant': REDACTED_VALUE,
      'X-File-Session': REDACTED_VALUE,
      'Accept': 'application/json',
    });
    expect(result.response?.headers).toEqual({
      'x-session-token': REDACTED_VALUE,
      'Content-Type': 'application/json',
    });
  });
});

describe('JSON bodies', () => {
  it('removes matching keys at any depth, inside arrays too, case-insensitively', () => {
    const payload = JSON.stringify({
      Password: 'a',
      user: { name: 'n', password: 'b' },
      items: [{ PASSWORD: 'c', id: 1 }, [{ password: 'd' }]],
    });
    const responseText = JSON.stringify([{ token: 't', ok: true }]);
    const result = redactOne(
      entry({
        request: { headers: {}, payload },
        response: { status: 200, headers: {}, responseText },
      }),
      ['password', 'TOKEN']
    );
    expect(result.request?.payload).toBe(
      '{"user":{"name":"n"},"items":[{"id":1},[{}]]}'
    );
    expect(result.response?.responseText).toBe('[{"ok":true}]');
  });

  it('treats a dotted prop as a path from the root and as a whole key', () => {
    const payload = JSON.stringify({
      User: { Password: 'a', name: 'n' },
      other: { user: { password: 'kept' } },
      nested: { 'user.password': 'b' },
      list: [{ user: { password: 'kept' } }],
    });
    const result = redactOne(entry({ request: { headers: {}, payload } }), [
      'user.password',
    ]);
    expect(JSON.parse(result.request?.payload as string)).toEqual({
      User: { name: 'n' },
      other: { user: { password: 'kept' } },
      nested: {},
      list: [{ user: { password: 'kept' } }],
    });
  });

  it('applies a dotted path to every element of a root array', () => {
    const payload = JSON.stringify([
      { user: { password: 'a', id: 1 } },
      { user: { password: 'b', id: 2 } },
    ]);
    const result = redactOne(entry({ request: { headers: {}, payload } }), [
      'user.password',
    ]);
    expect(result.request?.payload).toBe(
      '[{"user":{"id":1}},{"user":{"id":2}}]'
    );
  });

  it('returns the original string when nothing is removed', () => {
    const payload = '{\n  "id": 12345678901234567890,\n  "name": "n"\n}';
    const result = redactOne(entry({ request: { headers: {}, payload } }), [
      'password',
    ]);
    expect(result.request?.payload).toBe(payload);
  });

  it('leaves bodies that do not parse and hold no ignored key untouched', () => {
    const truncated = '{"id":1,"items":[1,2\n… [truncated, 200000 bytes]';
    const result = redactOne(
      entry({
        request: { headers: {}, payload: truncated },
        response: {
          status: 200,
          headers: {},
          responseText: '[binary body omitted]',
        },
      }),
      ['password']
    );
    expect(result.request?.payload).toBe(truncated);
    expect(result.response?.responseText).toBe('[binary body omitted]');
  });

  it('masks ignored keys in JSON bodies that were cut at the size limit', () => {
    const marker = '\n… [truncated, 200000 bytes]';
    const result = redactOne(
      entry({
        request: {
          headers: {},
          payload:
            '{"user":{"password":"pw-0","name":"n"},"token":"abc","items":[{"Token":"x"' +
            marker,
        },
        response: {
          status: 200,
          headers: {},
          responseText: '[{"id":1,"password": 42},{"password":"pw-cut' + marker,
        },
      }),
      ['password', 'token']
    );
    expect(result.request?.payload).toBe(
      '{"user":{"password":"[REDACTED]","name":"n"},"token":"[REDACTED]","items":[{"Token":"[REDACTED]"' +
        marker
    );
    expect(result.response?.responseText).toBe(
      '[{"id":1,"password": "[REDACTED]"},{"password":"[REDACTED]"' + marker
    );
  });

  it('serialises a non-string body before redacting it', () => {
    const result = redactOne(
      entry({
        request: {
          headers: {},
          payload: { password: 'a', id: 1 } as unknown as string,
        },
      }),
      ['password']
    );
    expect(result.request?.payload).toBe('{"id":1}');
  });

  it('fails closed when a parsed body is too deep to walk', () => {
    // JSON.parse copes with this depth, the recursive key removal does not.
    let deep = '"x"';
    for (let i = 0; i < 100000; i++) {
      deep = '[' + deep + ']';
    }
    const payload = '{"deep":' + deep + ',"password":"a"}';
    const result = redactOne(entry({ request: { headers: {}, payload } }), [
      'password',
    ]);
    expect(result.request?.payload).toBe(BODY_NOT_CAPTURED);
  });

  it('fails closed when truncated JSON has object or array values under ignored keys', () => {
    const marker = '\n… [truncated, 200000 bytes]';
    const withObject = redactOne(
      entry({
        request: {
          headers: {},
          payload:
            '{"credentials":{"secret":"abc","user":"u"},"other":"x' + marker,
        },
      }),
      ['credentials']
    );
    expect(withObject.request?.payload).toBe(BODY_NOT_CAPTURED);

    const withArray = redactOne(
      entry({
        response: {
          status: 200,
          headers: {},
          responseText: '{"tokens":["t1","t2"],"more":"x' + marker,
        },
      }),
      ['tokens']
    );
    expect(withArray.response?.responseText).toBe(BODY_NOT_CAPTURED);

    const withDottedObject = redactOne(
      entry({
        request: {
          headers: {},
          payload: '{"user":{"secret":{"raw":"xyz"},"name":"a' + marker,
        },
      }),
      ['user.secret']
    );
    expect(withDottedObject.request?.payload).toBe(BODY_NOT_CAPTURED);
  });
});

describe('form bodies and query parameters', () => {
  it('removes form params named like a prop, case-insensitively', () => {
    const result = redactOne(
      entry({
        request: {
          headers: {
            'Content-Type': 'application/x-www-form-urlencoded;charset=UTF-8',
          },
          payload: 'user=a%20b&PassWord=secret&pass%77ord=x&keep=1',
        },
      }),
      ['password']
    );
    expect(result.request?.payload).toBe('user=a%20b&keep=1');
  });

  it('treats a text body without content type as form data', () => {
    const result = redactOne(
      entry({ request: { headers: {}, payload: 'token=abc&page=2' } }),
      ['token']
    );
    expect(result.request?.payload).toBe('page=2');
  });

  it('leaves other text bodies alone', () => {
    const payload = 'token=abc is not a form';
    const result = redactOne(
      entry({
        request: { headers: { 'content-type': 'text/plain' }, payload },
      }),
      ['token']
    );
    expect(result.request?.payload).toBe(payload);
  });

  it('removes query params from the url and keeps the fragment', () => {
    expect(
      redactOne(
        entry({ url: 'https://api.example.com/a?Token=1&page=2#top' }),
        ['token']
      ).url
    ).toBe('https://api.example.com/a?page=2#top');
    expect(
      redactOne(entry({ url: 'https://api.example.com/a?token=1' }), ['TOKEN'])
        .url
    ).toBe('https://api.example.com/a');
    expect(
      redactOne(entry({ url: 'https://api.example.com/a?page=2' }), ['token'])
        .url
    ).toBe('https://api.example.com/a?page=2');
  });

  it('strips userinfo from URLs while keeping @ in path, query and fragment', () => {
    expect(
      redactOne(entry({ url: 'https://user:pass@api.example.com/v1?page=1' }))
        .url
    ).toBe('https://***@api.example.com/v1?page=1');
    expect(
      redactOne(entry({ url: 'http://secret@api.example.com/v1' })).url
    ).toBe('http://***@api.example.com/v1');
    expect(
      redactOne(entry({ url: 'https://user:p@ss@api.example.com/v1' })).url
    ).toBe('https://***@api.example.com/v1');
    expect(
      redactOne(
        entry({
          url: 'https://api.example.com/users/alice@example.com?email=bob@example.com#alice@example.com',
        })
      ).url
    ).toBe(
      'https://api.example.com/users/alice@example.com?email=bob@example.com#alice@example.com'
    );
  });

  it('redacts default sensitive query and fragment keys even with empty propsToIgnore', () => {
    const queryUrl =
      'https://api.example.com/auth?token=t1&access_token=t2&id_token=t3&refresh_token=t4&api_key=k1&apikey=k2&password=p1&secret=s1&jwt=j1&X-Amz-Security-Token=a1&X-Amz-Signature=a2&sig=s2&page=2';
    expect(redactOne(entry({ url: queryUrl })).url).toBe(
      'https://api.example.com/auth?token=[REDACTED]&access_token=[REDACTED]&id_token=[REDACTED]&refresh_token=[REDACTED]&api_key=[REDACTED]&apikey=[REDACTED]&password=[REDACTED]&secret=[REDACTED]&jwt=[REDACTED]&X-Amz-Security-Token=[REDACTED]&X-Amz-Signature=[REDACTED]&sig=[REDACTED]&page=2'
    );

    expect(
      redactOne(
        entry({
          url: 'https://api.example.com/cb#access_token=abc&token_type=bearer',
        })
      ).url
    ).toBe(
      'https://api.example.com/cb#access_token=[REDACTED]&token_type=bearer'
    );

    expect(
      redactOne(
        entry({
          url: 'https://api.example.com/app#/callback?id_token=xyz&state=ok',
        })
      ).url
    ).toBe(
      'https://api.example.com/app#/callback?id_token=[REDACTED]&state=ok'
    );
  });

  it('supports bracketed query and form parameters', () => {
    const formResult = redactOne(
      entry({
        request: {
          headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
          payload:
            'user[name]=alice&user[password]=secret&user%5Btoken%5D=tok&keep=1',
        },
      }),
      ['password', 'user.token']
    );
    expect(formResult.request?.payload).toBe('user[name]=alice&keep=1');

    expect(
      redactOne(
        entry({
          url: 'https://api.example.com/a?user[password]=secret&user[name]=alice',
        }),
        ['user.password']
      ).url
    ).toBe('https://api.example.com/a?user[name]=alice');

    expect(
      redactOne(
        entry({
          url: 'https://api.example.com/a?auth[token]=secret&page=1',
        })
      ).url
    ).toBe('https://api.example.com/a?auth[token]=[REDACTED]&page=1');
  });
});

describe('entries', () => {
  it('does not modify the input entries', () => {
    const input = entry({
      url: 'https://api.example.com/a?token=1',
      request: {
        headers: { Authorization: 'Bearer abc' },
        payload: '{"password":"a"}',
      },
      response: { errorText: 'Network request failed' },
      success: false,
    });
    const copy = JSON.parse(JSON.stringify(input));
    const result = redactOne(input, ['token', 'password']);
    expect(input).toEqual(copy);
    expect(result).toEqual({
      ...copy,
      url: 'https://api.example.com/a',
      request: { headers: { Authorization: REDACTED_VALUE }, payload: '{}' },
      response: { errorText: 'Network request failed' },
    });
  });
});

describe('lists', () => {
  it('merges lists without duplicates, empty strings or non-strings', () => {
    expect(
      mergeNetworkLogLists(
        ['a', ' b ', '', 5, null],
        ['a', 'c'],
        'not a list',
        undefined
      )
    ).toEqual(['a', 'b', 'c']);
  });

  it('matches props case-insensitively and keeps the default blacklist', () => {
    const rules = compileNetworkLogRedaction({
      propsToIgnore: ['Password', 'password', 'user.Token', 'a..b'],
      blacklist: ['example.com'],
    });
    expect(Array.from(rules.props)).toEqual(['password', 'user.token', 'a..b']);
    expect(rules.paths).toEqual([['user', 'token']]);
    expect(rules.blacklist).toEqual(['gleap.io', 'gleap.ai', 'example.com']);
  });
});

// The URL cases of the logging contract all Gleap SDKs share.
describe('logging contract: urls', () => {
  it.each([
    ['https://user:pass@a.com/x', 'https://***@a.com/x'],
    [
      'https://a.com/x?token=abc&tab=1',
      'https://a.com/x?token=[REDACTED]&tab=1',
    ],
    [
      'https://a.com/x?TOKEN=abc&tab=1',
      'https://a.com/x?TOKEN=[REDACTED]&tab=1',
    ],
    [
      'https://a.com/x?user%5Bpassword%5D=abc&user[name]=x',
      'https://a.com/x?user%5Bpassword%5D=[REDACTED]&user[name]=x',
    ],
    [
      'https://a.com/cb#access_token=abc&state=1',
      'https://a.com/cb#access_token=[REDACTED]&state=1',
    ],
    [
      'https://a.com/#/route?token=abc&x=1',
      'https://a.com/#/route?token=[REDACTED]&x=1',
    ],
    ['/api/me?api_key=abc', '/api/me?api_key=[REDACTED]'],
    [
      'https://a.com/p@2x.png?q=x#section',
      'https://a.com/p@2x.png?q=x#section',
    ],
    ['https://a.com/x?token=', 'https://a.com/x?token='],
    ['https://a.com/x?mytoken=abc', 'https://a.com/x?mytoken=abc'],
  ])('%s', (url, expected) => {
    expect(redactOne(entry({ url })).url).toBe(expected);
  });
});
