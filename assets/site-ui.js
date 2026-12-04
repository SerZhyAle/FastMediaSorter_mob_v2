/* Shared landing-page behavior; visual styling and the wave renderer remain unchanged. */
(function () {
    'use strict';
    var opener = null;
    var background = [];
    var previousOverflow = '';
    function fetchWithTimeout(url, options) {
        var controller = new AbortController();
        var timer = setTimeout(function () { controller.abort(); }, 15000);
        return fetch(url, Object.assign({}, options, { signal: controller.signal }))
            .finally(function () { clearTimeout(timer); });
    }
    function releaseUrl(value, repo) {
        try {
            var url = new URL(value);
            return url.protocol === 'https:' && url.hostname === 'github.com' &&
                url.pathname.indexOf('/' + repo + '/releases/download/') === 0;
        } catch (_) { return false; }
    }
    function releaseLabel(link, label, version) {
        var flavor = document.createElement('span');
        flavor.className = 'apk-flavor';
        flavor.textContent = label;
        var tag = document.createElement('span');
        tag.className = 'apk-ver';
        tag.textContent = version;
        link.append(flavor, document.createTextNode(' '), tag);
    }
    function renderEditionStatus(status, entry, lookupError) {
        status.textContent = status.dataset.readyLabel + ' ' + entry.version;
        if (entry.date) {
            status.appendChild(document.createTextNode(' \u00b7 '));
            var time = document.createElement('time');
            time.setAttribute('data-edition-date', '');
            time.dateTime = entry.date;
            time.textContent = entry.date;
            status.appendChild(time);
        }
        if (entry.prerelease) {
            status.appendChild(document.createTextNode(' (' + status.dataset.previewLabel + ')'));
        }
        if (entry.checksumUrl) {
            status.appendChild(document.createTextNode(' \u00b7 '));
            var checksum = document.createElement('a');
            checksum.className = 'edition-checksum';
            checksum.setAttribute('data-edition-checksum', '');
            checksum.href = entry.checksumUrl;
            if (entry.sha256) checksum.title = 'SHA-256: ' + entry.sha256;
            checksum.target = '_blank';
            checksum.rel = 'noopener';
            checksum.textContent = 'SHA-256';
            status.appendChild(checksum);
        }
        if (lookupError) status.appendChild(document.createTextNode(' ' + status.dataset.errorLabel));
    }
    function loadReleaseDownloads(box) {
        if (!box) return;
        var repo = 'SerZhyAle/FastMediaSorter_mob_v2';
        var listed = (box.getAttribute('data-flavors') || '').split(',').filter(Boolean);
        var cards = Array.from(document.querySelectorAll('[data-download-edition]'));
        var wanted = Array.from(new Set(listed.concat(cards.map(function (card) { return card.dataset.downloadEdition; }))));
        var latestBuilds = {};
        var lookupError = false;
        var labels = { standard: 'Standard', vr: 'VR', lite: 'Lite', photos: 'Photos', legacy: 'Legacy', wear: 'Wear OS', noLegal: 'noLegal' };
        var found = {};
        function readPage(page) {
            return fetchWithTimeout('https://api.github.com/repos/' + repo + '/releases?per_page=100&page=' + page,
                { headers: { Accept: 'application/vnd.github+json' } })
                .then(function (response) { if (!response.ok) throw new Error('releases ' + response.status); return response.json(); })
                .then(function (releases) {
                    if (!Array.isArray(releases)) throw new Error('Invalid release list');
                    releases.filter(function (release) { return !release.draft; })
                        .sort(function (a, b) { return String(b.published_at || b.created_at || '').localeCompare(String(a.published_at || a.created_at || '')); })
                        .forEach(function (release) {
                            wanted.forEach(function (flavor) {
                                if (found[flavor] && latestBuilds[flavor]) return;
                                var asset = (release.assets || []).find(function (item) {
                                    return typeof item.name === 'string' && item.name.toLowerCase().indexOf(('FastMediaSorter-' + flavor + '-').toLowerCase()) === 0 &&
                                        item.name.endsWith('.apk') && releaseUrl(item.browser_download_url, repo);
                                });
                                if (asset) {
                                    var rawDate = String(release.published_at || release.created_at || '');
                                    var date = /^\d{4}-\d{2}-\d{2}/.test(rawDate) ? rawDate.slice(0, 10) : '';
                                    var sidecar = (release.assets || []).find(function (item) {
                                        return item && typeof item.name === 'string' && item.name === asset.name + '.sha256' &&
                                            releaseUrl(item.browser_download_url, repo);
                                    });
                                    var tagName = release.tag_name || '';
                                    var checksumUrl = sidecar ? sidecar.browser_download_url :
                                        (tagName ? 'https://github.com/' + repo + '/releases/tag/' + encodeURIComponent(tagName) : '');
                                    var sha256 = typeof asset.digest === 'string' && /^sha256:[0-9a-f]{64}$/i.test(asset.digest) ?
                                        asset.digest.slice(7).toLowerCase() : '';
                                    var entry = {
                                        url: asset.browser_download_url, version: tagName, date: date,
                                        checksumUrl: checksumUrl, sha256: sha256, prerelease: !!release.prerelease
                                    };
                                    if (!latestBuilds[flavor]) latestBuilds[flavor] = entry;
                                    if (!release.prerelease && !found[flavor]) found[flavor] = entry;
                                }
                            });
                        });
                    if (releases.length === 100 && wanted.some(function (flavor) { return !found[flavor]; })) {
                        if (page < 3) return readPage(page + 1);
                        lookupError = true; // A bounded search is not proof that an older APK does not exist.
                    }
                });
        }
        // Keep verified results even if a later history page fails, and always retain the static history link.
        readPage(1).catch(function () { lookupError = true; }).finally(function () {
            cards.forEach(function (card) {
                var entry = latestBuilds[card.dataset.downloadEdition];
                var link = card.querySelector('[data-edition-apk]');
                var status = card.querySelector('.edition-build');
                if (entry) {
                    link.href = entry.url;
                    link.hidden = false;
                    renderEditionStatus(status, entry, lookupError);
                } else if (!lookupError) {
                    link.hidden = true;
                    link.removeAttribute('href');
                    status.textContent = status.dataset.missingLabel;
                } else if (lookupError) {
                    status.appendChild(document.createTextNode(' ' + status.dataset.errorLabel));
                }
            });
            if (!lookupError || Object.keys(found).length > 0) {
                Array.from(box.querySelectorAll('.apk-btn')).forEach(function (node) { node.remove(); });
                var fragment = document.createDocumentFragment();
                listed.forEach(function (flavor) {
                    if (!found[flavor]) return;
                    var item = found[flavor];
                    var link = document.createElement('a');
                    link.className = 'apk-btn' + (flavor === 'noLegal' ? ' apk-btn-nolegal' : '');
                    link.href = item.url;
                    if (item.date) link.setAttribute('data-release-date', item.date);
                    if (item.checksumUrl) link.setAttribute('data-checksum-url', item.checksumUrl);
                    var titleParts = [item.date, item.sha256 ? 'SHA-256: ' + item.sha256 : ''].filter(Boolean);
                    if (titleParts.length) link.title = titleParts.join(' \u00b7 ');
                    link.setAttribute('rel', 'noopener');
                    releaseLabel(link, labels[flavor] || flavor, item.version);
                    fragment.appendChild(link);
                });
                box.insertBefore(fragment, box.firstChild);
            }
            box.setAttribute('data-release-checked', lookupError ? 'error' : 'true');
        });
    }
    function prepareInventory(main, source) {
        var base = new URL(source, location.href);
        // The embedded inventory is a section of the landing, not a second page-level heading.
        main.querySelectorAll('h1').forEach(function (heading) {
            var sectionHeading = document.createElement('h2');
            Array.from(heading.attributes).forEach(function (attribute) { sectionHeading.setAttribute(attribute.name, attribute.value); });
            while (heading.firstChild) sectionHeading.appendChild(heading.firstChild);
            heading.replaceWith(sectionHeading);
        });
        main.querySelectorAll('script, style, iframe, object, embed, form, input, button, link, meta').forEach(function (node) { node.remove(); });
        main.querySelectorAll('*').forEach(function (node) {
            Array.from(node.attributes).forEach(function (attribute) {
                if (/^on/i.test(attribute.name) || attribute.name === 'srcdoc') node.removeAttribute(attribute.name);
            });
            ['href', 'src'].forEach(function (attribute) {
                if (!node.hasAttribute(attribute)) return;
                try {
                    var url = new URL(node.getAttribute(attribute), base);
                    if (!/^https?:$/.test(url.protocol) && !(attribute === 'href' && url.protocol === 'mailto:')) {
                        node.removeAttribute(attribute);
                    } else node.setAttribute(attribute, url.href);
                } catch (_) { node.removeAttribute(attribute); }
            });
            if (node.getAttribute('target') === '_blank') node.setAttribute('rel', 'noopener');
        });
    }
    function openDrawer() {
        var drawer = document.getElementById('detailDrawer');
        if (!drawer || !drawer.inert) return;
        opener = document.activeElement;
        drawer.inert = false;
        background = Array.from(document.body.children).filter(function (node) {
            return node !== drawer && node.id !== 'detailDrawerOverlay' && !/^(SCRIPT|STYLE)$/.test(node.tagName);
        }).map(function (node) { var old = node.inert; node.inert = true; return { node: node, old: old }; });
        previousOverflow = document.body.style.overflow;
        document.body.style.overflow = 'hidden';
        document.getElementById('detailDrawerClose').focus({ preventScroll: true });
    }
    function closeDrawer() {
        var drawer = document.getElementById('detailDrawer');
        if (!drawer || drawer.inert) return;
        drawer.inert = true;
        background.forEach(function (entry) { entry.node.inert = entry.old; });
        background = [];
        document.body.style.overflow = previousOverflow;
        if (opener && opener.isConnected) opener.focus({ preventScroll: true });
        opener = null;
    }
    document.addEventListener('keydown', function (event) {
        var drawer = document.getElementById('detailDrawer');
        if (!drawer || drawer.inert || event.key !== 'Tab') return;
        var controls = Array.from(drawer.querySelectorAll('a[href], button, input, [tabindex="0"]')).filter(function (node) {
            return !node.disabled && node.getClientRects().length;
        });
        var first = controls[0], last = controls[controls.length - 1];
        if (event.shiftKey && document.activeElement === first) { event.preventDefault(); last.focus(); }
        else if (!event.shiftKey && document.activeElement === last) { event.preventDefault(); first.focus(); }
    });
    function initScreenPreviews() {
        var cards = Array.from(document.querySelectorAll('.screenshot-card'));
        var hover = matchMedia('(hover: hover) and (pointer: fine)');
        var active = null;
        var pinned = false;
        var leaveTimer;
        function close() {
            clearTimeout(leaveTimer);
            if (active) active.open = false;
            active = null;
            pinned = false;
        }
        function position(card) {
            if (!hover.matches || !card.open) return;
            var preview = card.querySelector('.screenshot-preview');
            var rect = card.getBoundingClientRect();
            var width = preview.getBoundingClientRect().width;
            var header = document.querySelector('.site-header');
            var safeTop = Math.max(12, header ? header.getBoundingClientRect().bottom + 8 : 12);
            var above = Math.max(0, rect.top - safeTop - 8);
            var below = Math.max(0, innerHeight - rect.bottom - 20);
            var useAbove = above >= below;
            var room = useAbove ? above : below;
            // Shrink the image to available space instead of clamping it across its own trigger.
            preview.style.setProperty('--preview-limit', Math.max(0, Math.min(540, innerHeight * 0.6, room - 26)) + 'px');
            var height = preview.getBoundingClientRect().height;
            var left = Math.max(12, Math.min(innerWidth - width - 12, rect.left + (rect.width - width) / 2));
            var top = useAbove ? rect.top - height - 8 : rect.bottom + 8;
            preview.style.left = left + 'px';
            preview.style.top = top + 'px';
        }
        function open(card, pin) {
            clearTimeout(leaveTimer);
            if (active !== card) close();
            active = card;
            pinned = pin;
            card.open = true;
            requestAnimationFrame(function () { position(card); });
        }
        cards.forEach(function (card) {
            card.setAttribute('data-preview-enhanced', '');
            var summary = card.querySelector('summary');
            card.addEventListener('pointerenter', function (event) {
                clearTimeout(leaveTimer);
                if (hover.matches && event.pointerType !== 'touch' && !pinned) open(card, false);
            });
            card.addEventListener('pointerleave', function () {
                if (active === card && !pinned) leaveTimer = setTimeout(close, 180);
            });
            summary.addEventListener('focus', function () {
                // Touch and mouse focus must not turn the first click into a close action.
                if (summary.matches(':focus-visible') && active !== card) open(card, false);
            });
            card.addEventListener('focusout', function (event) {
                if (active === card && !pinned && !card.contains(event.relatedTarget)) close();
            });
            summary.addEventListener('click', function (event) {
                event.preventDefault();
                if (active === card && pinned) close();
                else open(card, true);
            });
            card.addEventListener('toggle', function () {
                summary.setAttribute('aria-expanded', String(card.open));
                if (card.open) position(card);
            });
            card.querySelector('img').addEventListener('load', function () { position(card); });
        });
        document.addEventListener('keydown', function (event) {
            if (event.key === 'Escape' && active) { event.preventDefault(); close(); }
        });
        document.addEventListener('pointerdown', function (event) {
            if (active && !active.contains(event.target)) close();
        });
        window.addEventListener('resize', close);
        window.addEventListener('scroll', function () {
            if (!active) return;
            var rect = active.getBoundingClientRect();
            if (rect.bottom < 0 || rect.top > innerHeight) close();
            else position(active);
        }, { passive: true });
        hover.addEventListener('change', close);
    }
    document.addEventListener('DOMContentLoaded', function () {
        initScreenPreviews();
        var panel = document.querySelector('.explorer-panel');
        if (!panel) return;
        function syncButtons() {
            panel.querySelectorAll('.variant-btn, .tab-btn, .scenario-pill-btn, .v1-cat-btn, .toggle-v3-btn').forEach(function (button) {
                button.setAttribute('aria-pressed', String(button.classList.contains('active')));
            });
        }
        new MutationObserver(syncButtons).observe(panel, { subtree: true, childList: true, attributes: true, attributeFilter: ['class'] });
        syncButtons();
    });
    window.SiteUI = {
        fetch: fetchWithTimeout, loadReleaseDownloads: loadReleaseDownloads, releaseUrl: releaseUrl, releaseLabel: releaseLabel,
        prepareInventory: prepareInventory, openDrawer: openDrawer, closeDrawer: closeDrawer,
        initTheme: function (button, meta, apply) {
            apply(document.documentElement.getAttribute('data-theme') === 'light' ? 'light' : 'dark', false);
        }
    };
}());
