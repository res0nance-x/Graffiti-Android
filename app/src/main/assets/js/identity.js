import { graffiti } from './graffiti-api.js';
import { buildTable } from './table.js';
import { showDialog } from './dialog.js';
import { onSectionShow } from './app.js';
const identitiesTable = document.getElementById('identities');
const peersTable = document.getElementById('peers');
export async function refreshIdentities() {
    if (!identitiesTable)
        return;
    const [{ identities }, node] = await Promise.all([
        graffiti.listIdentities(),
        graffiti.nodeInfo(),
    ]);
    buildTable(identitiesTable, identities, {
        nodeKey: node.peerKey,
        onAddToPeers: async (item) => {
            try {
                await graffiti.identityToPeer(item.key);
                await refreshPeers();
            }
            catch (err) {
                alert(`Add to peers failed: ${err.message}`);
            }
        },
        onTogglePersist: async (item) => {
            try {
                await graffiti.setIdentityPersistence(item.key, !item.persistent);
                await refreshIdentities();
            }
            catch (err) {
                alert(`Persistence update failed: ${err.message}`);
            }
        },
        onToggleIgnore: async (item) => {
            try {
                await graffiti.setIdentityIgnored(item.key, !item.ignored);
                await refreshIdentities();
            }
            catch (err) {
                alert(`Ignore update failed: ${err.message}`);
            }
        },
        onExport: (item) => {
            void promptAndExportIdentity(item);
        },
        onRemove: async (item) => {
            const iden = item;
            if (iden.key === node.peerKey) {
                alert("Cannot remove the server node identity.");
                return;
            }
            if (!confirm(`Remove identity "${iden.name}"? This cannot be undone.`))
                return;
            try {
                await graffiti.removeIdentity(iden.key);
                await refreshIdentities();
            }
            catch (err) {
                alert(`Remove failed: ${err.message}`);
            }
        },
    });
}
export async function refreshPeers() {
    if (!peersTable)
        return;
    const { peers } = await graffiti.listPeers();
    buildTable(peersTable, peers, {
        onRemove: async (item) => {
            if (!confirm(`Remove peer "${item.name}"?`))
                return;
            try {
                await graffiti.removePeer(item.key);
                await refreshPeers();
            }
            catch (err) {
                alert(`Remove failed: ${err.message}`);
            }
        },
        onExport: (item) => graffiti.exportPeer(item.key),
    });
}
export async function refresh() {
    await Promise.all([refreshIdentities(), refreshPeers(), refreshWhitelist()]);
}
// ── Create / Export / Import Identity (.gsk) ─────────────────────────────────
export async function promptAndExportIdentity(item) {
    const data = await showDialog({
        title: `Export ${item.name} (.gsk)`,
        templateId: 'tpl-gsk-export',
        confirmLabel: 'Export .gsk'
    });
    if (!data)
        return;
    const password = data.password || '';
    const confirmPassword = data.confirmPassword || '';
    if (!password) {
        alert('A passphrase is required.');
        return;
    }
    if (password !== confirmPassword) {
        alert('Passphrases do not match.');
        return;
    }
    try {
        await graffiti.exportIdentity(item.key, password, (data.label || '').trim());
    }
    catch (err) {
        alert(`Export failed: ${err.message}`);
    }
}
export async function promptAndImportGskFile(file) {
    const data = await showDialog({
        title: `Import ${file.name}`,
        templateId: 'tpl-gsk-import',
        confirmLabel: 'Import'
    });
    if (!data)
        return;
    const password = data.password || '';
    if (!password) {
        alert('A passphrase is required.');
        return;
    }
    const persistent = data.saveOnDevice === 'on';
    try {
        const res = await graffiti.importIdentity(file, password, persistent);
        await refreshIdentities();
        const labelNote = res.label ? ` (${res.label})` : '';
        alert(`Imported identity ${res.name}${labelNote}.`);
    }
    catch (err) {
        alert(`Import failed: ${err.message}`);
    }
}
document.getElementById('create-identity')?.addEventListener('click', async () => {
    const data = await showDialog({
        title: 'Create Identity',
        templateId: 'tpl-identity-create',
        confirmLabel: 'Create'
    });
    if (!data)
        return;
    const saveOnDevice = data.saveOnDevice === 'on';
    try {
        await graffiti.createIdentity(saveOnDevice);
        await refreshIdentities();
    }
    catch (err) {
        alert(`Create identity failed: ${err.message}`);
    }
});
document.getElementById('import-identity')?.addEventListener('click', () => {
    document.getElementById('import-identity-file')?.click();
});
document.getElementById('import-identity-file')?.addEventListener('change', async (e) => {
    const input = e.target;
    const file = input.files?.[0];
    if (!file)
        return;
    try {
        await promptAndImportGskFile(file);
    }
    finally {
        input.value = '';
    }
});
const identitySection = document.getElementById('section-identity');
identitySection?.addEventListener('dragover', (e) => {
    if (e.dataTransfer?.types.includes('Files')) {
        e.preventDefault();
    }
});
identitySection?.addEventListener('drop', async (e) => {
    const file = e.dataTransfer?.files?.[0];
    if (!file || !file.name.toLowerCase().endsWith('.gsk'))
        return;
    e.preventDefault();
    await promptAndImportGskFile(file);
});
// ── Import Peer ───────────────────────────────────────────────────────────────
document.getElementById('import-peer')?.addEventListener('click', () => {
    document.getElementById('import-peer-file')?.click();
});
document.getElementById('import-peer-file')?.addEventListener('change', async (e) => {
    const input = e.target;
    const file = input.files?.[0];
    if (!file)
        return;
    try {
        await graffiti.importPeer(file);
        await refreshPeers();
    }
    catch (err) {
        alert(`Import failed: ${err.message}`);
    }
    finally {
        input.value = '';
    }
});
// ── Whitelist Toggle ─────────────────────────────────────────────────────────
const whitelistToggle = document.getElementById('whitelist-toggle');
export async function refreshWhitelist() {
    if (!whitelistToggle)
        return;
    try {
        const res = await graffiti.getWhitelist();
        whitelistToggle.checked = res.enabled;
    }
    catch (_) { }
}
whitelistToggle?.addEventListener('change', async () => {
    try {
        await graffiti.setWhitelist(whitelistToggle.checked);
    }
    catch (err) {
        alert(`Failed to update whitelist: ${err.message}`);
        await refreshWhitelist();
    }
});
export async function applyContactsState(identities, peers) {
    if (identitiesTable) {
        try {
            const node = await graffiti.nodeInfo();
            buildTable(identitiesTable, identities, {
                nodeKey: node.peerKey,
                onAddToPeers: async (item) => {
                    try {
                        await graffiti.identityToPeer(item.key);
                    }
                    catch (err) {
                        alert(`Add to peers failed: ${err.message}`);
                    }
                },
                onTogglePersist: async (item) => {
                    try {
                        await graffiti.setIdentityPersistence(item.key, !item.persistent);
                    }
                    catch (err) {
                        alert(`Persistence update failed: ${err.message}`);
                    }
                },
                onToggleIgnore: async (item) => {
                    try {
                        await graffiti.setIdentityIgnored(item.key, !item.ignored);
                    }
                    catch (err) {
                        alert(`Ignore update failed: ${err.message}`);
                    }
                },
                onExport: (item) => {
                    void promptAndExportIdentity(item);
                },
                onRemove: async (item) => {
                    const iden = item;
                    if (iden.key === node.peerKey) {
                        alert("Cannot remove the server node identity.");
                        return;
                    }
                    if (!confirm(`Remove identity "${iden.name}"? This cannot be undone.`))
                        return;
                    try {
                        await graffiti.removeIdentity(iden.key);
                    }
                    catch (err) {
                        alert(`Remove failed: ${err.message}`);
                    }
                },
            });
        }
        catch (e) {
            console.warn('Failed to render identities table:', e);
        }
    }
    if (peersTable) {
        buildTable(peersTable, peers, {
            onRemove: async (item) => {
                if (!confirm(`Remove peer "${item.name}"?`))
                    return;
                try {
                    await graffiti.removePeer(item.key);
                }
                catch (err) {
                    alert(`Remove failed: ${err.message}`);
                }
            },
            onExport: (item) => graffiti.exportPeer(item.key),
        });
    }
}
export function applyWhitelistState(enabled) {
    if (whitelistToggle) {
        whitelistToggle.checked = enabled;
    }
}
onSectionShow('section-identity', refresh);
//# sourceMappingURL=identity.js.map