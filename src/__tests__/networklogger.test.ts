import GleapNetworkIntercepter, { MAX_BODY_LENGTH } from '../networklogger';
import { BODY_NOT_CAPTURED } from '../networkLogSanitizer';

describe('GleapNetworkIntercepter', () => {
  beforeEach(() => {
    jest.useFakeTimers();
  });

  afterEach(() => {
    jest.useRealTimers();
  });

  it('skips XHR open and header tracking while stopped', () => {
    const logger = new GleapNetworkIntercepter();
    logger.setStopped(true);

    const xhr = {
      addEventListener: jest.fn(),
    };
    logger.handleXhrOpen(xhr, 'POST', 'https://api.example.com/items');
    logger.handleXhrHeader(xhr, 'Content-Type', 'application/json');

    // Resuming after open() does not create a record for an XHR opened while stopped.
    logger.setStopped(false);
    const record = logger.handleXhrSend(xhr, '{"a":1}');
    expect(record).toBeNull();
    expect(xhr.addEventListener).not.toHaveBeenCalled();
  });

  it('cancels pending push timers and ignores late fetch bodies when stopped', () => {
    const logger = new GleapNetworkIntercepter();
    const onUpdated = jest.fn();
    logger.setUpdatedCallback(onUpdated);

    const record = logger.handleFetchStart([
      'https://api.example.com/slow',
      { method: 'GET' },
    ]);
    expect(record).not.toBeNull();

    let resolveBody: (text: string) => void = () => {};
    const fakeResponse = {
      status: 200,
      statusText: 'OK',
      headers: { 'content-type': 'application/json' },
      clone: () => ({
        text: () =>
          new Promise<string>((resolve) => {
            resolveBody = resolve;
          }),
      }),
    };

    logger.handleFetchResponse(record as any, fakeResponse);
    logger.setStopped(true);
    resolveBody('{"late":true}');
    jest.runAllTimers();

    expect(onUpdated).not.toHaveBeenCalled();
  });

  it('caps large JSON xhr.response objects without exceeding MAX_BODY_LENGTH', () => {
    const logger = new GleapNetworkIntercepter();
    const listeners: { [event: string]: () => void } = {};
    const bigPayload: { [key: string]: string } = {};
    for (let i = 0; i < 400; i++) {
      bigPayload['k' + i] = 'x'.repeat(1000);
    }

    const xhr = {
      responseType: 'json',
      response: bigPayload,
      status: 200,
      statusText: 'OK',
      addEventListener: (event: string, cb: () => void) => {
        listeners[event] = cb;
      },
      getAllResponseHeaders: () => 'content-type: application/json\r\n',
    };

    logger.handleXhrOpen(xhr, 'GET', 'https://api.example.com/big');
    logger.handleXhrSend(xhr, null);
    listeners.loadend?.();

    const requests = logger.getRequests();
    expect(requests).toHaveLength(1);
    const text = requests[0]?.response?.responseText ?? '';
    expect(text.length).toBeLessThanOrEqual(MAX_BODY_LENGTH + 64);
    expect(text).toContain('[truncated');
  });

  it('handles circular xhr.response objects safely', () => {
    const logger = new GleapNetworkIntercepter();
    const listeners: { [event: string]: () => void } = {};
    const circular: any = { name: 'loop' };
    circular.self = circular;

    const xhr = {
      responseType: 'json',
      response: circular,
      status: 200,
      statusText: 'OK',
      addEventListener: (event: string, cb: () => void) => {
        listeners[event] = cb;
      },
      getAllResponseHeaders: () => 'content-type: application/json\r\n',
    };

    logger.handleXhrOpen(xhr, 'GET', 'https://api.example.com/loop');
    logger.handleXhrSend(xhr, null);
    listeners.loadend?.();

    const requests = logger.getRequests();
    expect(requests).toHaveLength(1);
    expect(requests[0]?.response?.responseText).toBe(BODY_NOT_CAPTURED);
  });
});
