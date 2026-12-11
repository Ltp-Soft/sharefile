const SHARE_CACHE = 'void-share-target-v1';

self.addEventListener('install', (event) => {
  self.skipWaiting();
});

self.addEventListener('activate', (event) => {
  event.waitUntil(self.clients.claim());
});

self.addEventListener('fetch', (event) => {
  const url = new URL(event.request.url);

  // Intercept Web Share Target POSTs from Android Share Sheet
  if (url.pathname === '/share-target' && event.request.method === 'POST') {
    event.respondWith(
      (async () => {
        try {
          const formData = await event.request.formData();
          const cache = await caches.open(SHARE_CACHE);

          // Clear previous shared entries
          const existingKeys = await cache.keys();
          await Promise.all(existingKeys.map((k) => cache.delete(k)));

          const title = formData.get('title') || '';
          const text = formData.get('text') || '';
          const sharedUrl = formData.get('url') || '';
          const files = formData.getAll('files').filter((f) => f && typeof f !== 'string');

          const meta = {
            title: String(title),
            text: String(text),
            url: String(sharedUrl),
            fileCount: files.length,
            ts: Date.now(),
          };
          await cache.put(
            '/__void_share_meta.json',
            new Response(JSON.stringify(meta), {
              headers: { 'Content-Type': 'application/json' },
            })
          );

          for (let i = 0; i < files.length; i += 1) {
            const file = files[i];
            const buf = await file.arrayBuffer();
            await cache.put(
              `/__void_share_file_${i}`,
              new Response(buf, {
                headers: {
                  'Content-Type': file.type || 'application/octet-stream',
                  'X-Void-Filename': encodeURIComponent(file.name || `shared-${i}`),
                },
              })
            );
          }
        } catch (err) {
          console.error('Share target cache error:', err);
        }
        return Response.redirect('/?shared=1', 303);
      })()
    );
  }
});
