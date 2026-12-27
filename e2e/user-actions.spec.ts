import { test, expect, Page, Route } from '@playwright/test';

const BASE_URL = process.env.BASE_URL ?? 'http://localhost:8080';

// Requests made through a service worker bypass page.route.
test.use({ serviceWorkers: 'block' });

const channel = (name: string) => ({
  id: name,
  broadcaster_login: name,
  display_name: name,
  thumbnail_url: '',
  is_live: false,
});

async function openApp(page: Page, overrides: Record<string, (route: Route) => unknown>) {
  const responses: Record<string, unknown> = {
    '/api/user': { id: 'u1', login: 'tester', display_name: 'Tester', profile_image_url: '' },
    '/api/config': { twitchClientId: 'fake' },
    '/api/followed': { categories: [{ id: 'c1', name: 'Chess', box_art_url: '' }] },
    '/api/tag-filters': { filters: [] },
    '/api/ignored-streamers': { streamers: [] },
    '/api/top-game-ids': { gameIds: [] },
  };
  await page.route('**/api/**', async (route) => {
    const path = new URL(route.request().url()).pathname;
    if (overrides[path]) return overrides[path](route);
    if (path in responses) return route.fulfill({ json: responses[path] });
    return route.abort();
  });
  await page.goto(BASE_URL);
  await expect(page.getByText('Welcome, Tester!')).toBeVisible();
}

test('a slow channel search does not overwrite a newer one', async ({ page }) => {
  let slowSearchDone = false;
  await openApp(page, {
    '/api/search/channels': async (route) => {
      const query = new URL(route.request().url()).searchParams.get('query')!;
      if (query === 'ni') await new Promise((resolve) => setTimeout(resolve, 1500));
      await route.fulfill({ json: { data: [channel(`result-${query}`)] } }).catch(() => {});
      if (query === 'ni') slowSearchDone = true;
    },
  });
  const input = page.getByPlaceholder('Type a streamer name...');

  const slowSearch = page.waitForRequest(/channels\?query=ni$/);
  await input.fill('ni');
  await slowSearch;
  await input.fill('ninja');

  await expect(page.getByText('result-ninja', { exact: true })).toBeVisible();
  await expect.poll(() => slowSearchDone).toBe(true);
  await page.waitForTimeout(200);
  await expect(page.getByText('result-ninja', { exact: true })).toBeVisible();
  await expect(page.getByText('result-ni', { exact: true })).toHaveCount(0);
});

test('typing quickly sends one channel search', async ({ page }) => {
  const queries: string[] = [];
  await openApp(page, {
    '/api/search/channels': (route) => {
      const query = new URL(route.request().url()).searchParams.get('query')!;
      queries.push(query);
      return route.fulfill({ json: { data: [channel(`result-${query}`)] } });
    },
  });

  await page.getByPlaceholder('Type a streamer name...').pressSequentially('ninja', { delay: 30 });

  await expect(page.getByText('result-ninja', { exact: true })).toBeVisible();
  expect(queries).toEqual(['ninja']);
});

test('a failed action is reported and can be retried', async ({ page }) => {
  let attempts = 0;
  await openApp(page, {
    '/api/unfollow/c1': (route) => {
      attempts += 1;
      return attempts === 1
        ? route.fulfill({ status: 500, body: 'boom' })
        : route.fulfill({ body: 'ok' });
    },
  });
  const unfollow = page.getByRole('button', { name: 'Unfollow' });
  const failure = page.getByText("Error: That didn't work. Please try again.");

  await unfollow.click();
  await expect(failure).toBeVisible();

  await unfollow.click();
  await expect(failure).toHaveCount(0);
  expect(attempts).toBe(2);
});
