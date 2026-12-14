// Idle / Connection Hub View Controller
// Handles LAN mDNS discovery, connected USB/Wi-Fi devices, Saved Profiles, Direct IP, Demo Mode & Smart VPN notice.

import { api } from './api.js';
import { ICONS } from './icons.js';

const LAST_DIRECT_KEY = 'picophone_last_direct_endpoint';

function escapeHtml(str) {
  return String(str ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;');
}

function parseEndpoint(raw) {
  const trimmed = String(raw || '').trim();
  if (!trimmed) return null;
  // Support IPv4:port or bare IPv4/hostname (default port 5555)
  const lastColon = trimmed.lastIndexOf(':');
  if (lastColon > 0 && !trimmed.endsWith(']')) {
    const host = trimmed.slice(0, lastColon).trim();
    const port = Number(trimmed.slice(lastColon + 1).trim());
    if (host && Number.isInteger(port) && port >= 1 && port <= 65535) {
      return { host, port };
    }
    return null;
  }
  return { host: trimmed, port: 5555 };
}

export class ConnectionHub {
  constructor({
    rootEl,
    toast,
    onStartMirror,
    onOpenWizard,
    onOpenSettings,
    onMdnsUpdate,
  }) {
    this.rootEl = rootEl;
    this.toast = toast;
    this.onStartMirror = onStartMirror;
    this.onOpenWizard = onOpenWizard;
    this.onOpenSettings = onOpenSettings;
    this.onMdnsUpdate = onMdnsUpdate;

    this.health = null;
    this.devices = [];
    this.mdnsServices = [];
    this.profiles = [];
    this.vpnDismissed = false;
    this.editingProfileId = null;
    this.scanning = false;
    this.pollTimer = null;
    this.active = true;

    this._renderShell();
    this._bindStaticEvents();
  }

  setActive(isActive) {
    this.active = Boolean(isActive);
    if (this.active) {
      this.refreshAll({ silent: true });
      this._startPolling();
    } else {
      this._stopPolling();
    }
  }

  async refreshAll({ triggerMdns = false, silent = false } = {}) {
    if (this.scanning && !triggerMdns) return;
    this.scanning = true;
    this._setScanBusy(true);

    try {
      const [healthRes, devicesRes, mdnsRes, profilesRes] = await Promise.allSettled([
        api.getHealth(),
        api.getDevices(),
        triggerMdns ? api.refreshMdns() : api.getMdns(),
        api.getProfiles(),
      ]);

      if (healthRes.status === 'fulfilled') {
        this.health = healthRes.value;
      }
      if (devicesRes.status === 'fulfilled') {
        this.devices = Array.isArray(devicesRes.value?.devices) ? devicesRes.value.devices : [];
      }
      if (mdnsRes.status === 'fulfilled') {
        this.mdnsServices = Array.isArray(mdnsRes.value?.services) ? mdnsRes.value.services : [];
        this.onMdnsUpdate?.(this.mdnsServices);
      }
      if (profilesRes.status === 'fulfilled') {
        this.profiles = Array.isArray(profilesRes.value?.profiles) ? profilesRes.value.profiles : [];
      }

      this._renderHealth();
      this._renderProfiles();
      this._renderDiscovered();

      if (triggerMdns && !silent) {
        const count = this.devices.length + this.mdnsServices.length;
        this.toast.info(count > 0 ? `扫描完成，发现 ${count} 个设备服务` : '扫描完成，暂未发现局域网新设备');
      }
    } catch (err) {
      if (!silent) {
        this.toast.error(err.message || '刷新设备列表失败');
      }
    } finally {
      this.scanning = false;
      this._setScanBusy(false);
    }
  }

  _startPolling() {
    this._stopPolling();
    this.pollTimer = setInterval(() => {
      if (this.active && !document.hidden) {
        this.refreshAll({ silent: true });
      }
    }, 6000);
  }

  _stopPolling() {
    if (this.pollTimer) {
      clearInterval(this.pollTimer);
      this.pollTimer = null;
    }
  }

  _renderShell() {
    const savedEndpoint = (() => {
      try {
        return localStorage.getItem(LAST_DIRECT_KEY) || '';
      } catch {
        return '';
      }
    })();

    this.rootEl.innerHTML = `
      <div class="hub-container">
        <!-- Top Spatial Header -->
        <header class="hub-header">
          <div class="hub-brand">
            <div class="hub-brand-icon">
              <img src="/icons/icon.svg" alt="PicoPhone 图标" />
            </div>
            <div class="hub-brand-text">
              <h1>PicoPhone 手机镜像</h1>
              <p class="hub-brand-sub">面向 PICO Space Pro 的空间级 Android 手机镜像</p>
            </div>
          </div>

          <div class="hub-header-actions">
            <div class="health-pill" id="hub-health-pill" title="本地镜像服务状态">
              <span class="status-dot is-connecting" id="hub-health-dot"></span>
              <span id="hub-health-label">正在检测服务…</span>
            </div>
            <button type="button" class="icon-btn" id="hub-settings-btn" aria-label="打开镜像设置" data-tooltip="画质与空间设置">
              ${ICONS.settings}
            </button>
          </div>
        </header>

        <!-- Smart VPN Notice Banner -->
        <div class="vpn-banner" id="hub-vpn-banner" hidden>
          <span class="vpn-banner-icon">${ICONS.shieldAlert}</span>
          <div class="vpn-banner-content">
            <strong>检测到本机 VPN 已开启</strong>
            <p>如果无法自动发现或连接局域网手机，请在 VPN 设置中开启「绕过局域网 / 允许局域网直连」后重试。</p>
          </div>
          <button type="button" class="icon-btn" id="hub-vpn-dismiss" aria-label="关闭提示">
            ${ICONS.close}
          </button>
        </div>

        <!-- Main Responsive Grid -->
        <div class="hub-grid">
          <!-- Left Phone Silhouette Hero Card -->
          <aside class="glass-card hub-hero-card">
            <div class="phone-silhouette" aria-hidden="true">
              <div class="phone-silhouette-screen">
                <div class="phone-silhouette-pill"></div>
                <div class="phone-silhouette-radar">${ICONS.wifi}</div>
                <div class="phone-silhouette-home"></div>
              </div>
            </div>

            <div class="hub-hero-right">
              <div class="hub-hero-copy">
                <h2>在空间中随时掌控手机</h2>
                <p>支持息屏镜像、超低延迟音画同步、手势防抖点击、中文键盘输入与文件拖放。</p>
              </div>

              <div class="hub-hero-actions">
                <button type="button" class="btn btn-primary" id="hub-wizard-btn">
                  ${ICONS.qr}
                  <span>无线调试配对向导</span>
                </button>
                <button type="button" class="btn btn-demo" id="hub-demo-btn">
                  ${ICONS.sparkles}
                  <span>演示体验模式</span>
                </button>
              </div>

              <div class="hub-ip-meta tabular-nums" id="hub-local-ip-meta">
                <span>正在获取本机局域网信息…</span>
              </div>
            </div>
          </aside>

          <!-- Right Panels: Saved Profiles + Auto-Discovered LAN/USB + Direct IP -->
          <div class="hub-panels">
            <!-- Saved Devices -->
            <section class="glass-card hub-section" aria-labelledby="saved-devices-heading">
              <div class="hub-section-header">
                <div class="hub-section-title" id="saved-devices-heading">
                  ${ICONS.bookmark}
                  <span>已保存设备</span>
                </div>
                <span class="badge badge-offline tabular-nums" id="hub-profiles-count">0 台</span>
              </div>
              <div class="device-list" id="hub-profiles-list"></div>
            </section>

            <!-- Auto-Discovered LAN & Connected USB/Wi-Fi Devices -->
            <section class="glass-card hub-section" aria-labelledby="discovered-devices-heading">
              <div class="hub-section-header">
                <div class="hub-section-title" id="discovered-devices-heading">
                  ${ICONS.radar}
                  <span>局域网发现与已连接设备</span>
                </div>
                <div style="display:flex; align-items:center; gap:8px;">
                  <span class="scan-indicator" id="hub-scan-status">
                    <span class="scan-dot"></span>
                    <span>实时扫描中</span>
                  </span>
                  <button type="button" class="btn btn-secondary btn-sm" id="hub-refresh-btn">
                    ${ICONS.refresh}
                    <span>刷新扫描</span>
                  </button>
                </div>
              </div>
              <div class="device-list" id="hub-discovered-list"></div>
            </section>

            <!-- Direct IP Quick Connect -->
            <section class="glass-card hub-section" aria-labelledby="direct-ip-heading">
              <div class="hub-section-header">
                <div class="hub-section-title" id="direct-ip-heading">
                  ${ICONS.link}
                  <span>IP 直接连接</span>
                </div>
                <span style="font-size:12px; color:var(--text-muted);">支持无线调试端口或 tcpip 5555</span>
              </div>
              <form class="direct-connect-form" id="hub-direct-form">
                <input
                  type="text"
                  class="input-field tabular-nums"
                  id="hub-direct-endpoint"
                  placeholder="输入手机 IP:端口（如 192.168.1.88:5555）"
                  value="${escapeHtml(savedEndpoint)}"
                  required
                />
                <input
                  type="text"
                  class="input-field"
                  id="hub-direct-alias"
                  placeholder="备注名（可选）"
                  maxlength="32"
                />
                <button type="submit" class="btn btn-secondary" id="hub-direct-submit">
                  ${ICONS.play}
                  <span>连接镜像</span>
                </button>
              </form>
            </section>
          </div>
        </div>
      </div>
    `;
  }

  _bindStaticEvents() {
    this.rootEl.querySelector('#hub-settings-btn').addEventListener('click', () => {
      this.onOpenSettings?.();
    });

    this.rootEl.querySelector('#hub-wizard-btn').addEventListener('click', () => {
      this.onOpenWizard?.();
    });

    this.rootEl.querySelector('#hub-demo-btn').addEventListener('click', () => {
      this.onStartMirror?.({
        mode: 'demo',
        deviceName: '演示手机 · Android 16',
      });
    });

    this.rootEl.querySelector('#hub-refresh-btn').addEventListener('click', () => {
      this.refreshAll({ triggerMdns: true, silent: false });
    });

    this.rootEl.querySelector('#hub-vpn-dismiss').addEventListener('click', () => {
      this.vpnDismissed = true;
      this.rootEl.querySelector('#hub-vpn-banner').hidden = true;
    });

    // Direct IP quick connect form
    this.rootEl.querySelector('#hub-direct-form').addEventListener('submit', async (e) => {
      e.preventDefault();
      const endpointEl = this.rootEl.querySelector('#hub-direct-endpoint');
      const aliasEl = this.rootEl.querySelector('#hub-direct-alias');
      const submitBtn = this.rootEl.querySelector('#hub-direct-submit');

      const parsed = parseEndpoint(endpointEl.value);
      if (!parsed) {
        this.toast.warn('请输入正确的 IP:端口，例如 192.168.1.88:5555');
        endpointEl.focus();
        return;
      }

      try {
        localStorage.setItem(LAST_DIRECT_KEY, `${parsed.host}:${parsed.port}`);
      } catch {
        // ignore
      }

      submitBtn.disabled = true;
      try {
        const res = await api.connect({
          host: parsed.host,
          port: parsed.port,
          alias: aliasEl.value.trim(),
        });
        this.toast.success(`已连接 ${res.serial || `${parsed.host}:${parsed.port}`}`);
        this.onStartMirror?.({
          mode: 'live',
          serial: res.serial || `${parsed.host}:${parsed.port}`,
          deviceName: aliasEl.value.trim() || res.device?.model || res.serial,
        });
      } catch (err) {
        this.toast.error(err.message || '直连失败，请确认手机无线调试已开启');
      } finally {
        submitBtn.disabled = false;
      }
    });
  }

  _setScanBusy(busy) {
    const btn = this.rootEl.querySelector('#hub-refresh-btn');
    if (btn) {
      btn.classList.toggle('is-spinning', busy);
      btn.disabled = busy;
    }
  }

  _renderHealth() {
    const dot = this.rootEl.querySelector('#hub-health-dot');
    const label = this.rootEl.querySelector('#hub-health-label');
    const ipMeta = this.rootEl.querySelector('#hub-local-ip-meta');
    const vpnBanner = this.rootEl.querySelector('#hub-vpn-banner');

    if (!this.health) {
      dot.className = 'status-dot is-error';
      label.textContent = '服务未响应';
      return;
    }

    const ready = this.health.adbAvailable && this.health.scrcpyServerAvailable;
    dot.className = `status-dot ${ready ? 'is-online' : 'is-connecting'}`;
    label.textContent = ready
      ? `就绪 · scrcpy ${this.health.scrcpyVersion || '5.1'}`
      : 'ADB / 组件未就绪';

    const ips = Array.isArray(this.health.localIps) ? this.health.localIps : [];
    ipMeta.textContent = ips.length > 0
      ? `本机局域网 IP：${ips.join(' / ')}`
      : '未检测到局域网 Wi-Fi IP，可直接使用演示模式或 USB-C 连接';

    vpnBanner.hidden = !this.health.vpnDetected || this.vpnDismissed;
  }

  _renderProfiles() {
    const listEl = this.rootEl.querySelector('#hub-profiles-list');
    const countEl = this.rootEl.querySelector('#hub-profiles-count');
    countEl.textContent = `${this.profiles.length} 台`;

    if (this.profiles.length === 0) {
      listEl.innerHTML = `
        <div class="empty-state">
          暂无已保存手机
          <small>完成一次无线配对或 IP 连接后，设备将自动保存于此，支持一键镜像</small>
        </div>
      `;
      return;
    }

    const onlineSerials = new Set(
      this.devices.filter((d) => d.state === 'device').map((d) => d.serial)
    );

    listEl.innerHTML = '';
    for (const profile of this.profiles) {
      const isOnline = onlineSerials.has(profile.serial);
      const displayName = profile.name || profile.model || profile.serial;
      const endpointText = profile.host && profile.port ? `${profile.host}:${profile.port}` : profile.serial;

      const row = document.createElement('div');
      row.className = 'device-row';

      if (this.editingProfileId === profile.id) {
        row.innerHTML = `
          <div class="device-row-main" style="width:100%;">
            <input type="text" class="input-field" id="edit-profile-input" value="${escapeHtml(displayName)}" maxlength="32" />
            <button type="button" class="btn btn-primary btn-sm" data-act="save-edit">保存</button>
            <button type="button" class="btn btn-ghost btn-sm" data-act="cancel-edit">取消</button>
          </div>
        `;
        const input = row.querySelector('#edit-profile-input');
        const save = async () => {
          const newName = input.value.trim();
          if (!newName) return;
          try {
            await api.updateProfile(profile.id, { name: newName });
            this.editingProfileId = null;
            this.toast.success('设备名称已更新');
            this.refreshAll({ silent: true });
          } catch (err) {
            this.toast.error(err.message || '保存备注名失败');
          }
        };
        row.querySelector('[data-act="save-edit"]').addEventListener('click', save);
        row.querySelector('[data-act="cancel-edit"]').addEventListener('click', () => {
          this.editingProfileId = null;
          this._renderProfiles();
        });
        input.addEventListener('keydown', (e) => {
          if (e.key === 'Enter') save();
          if (e.key === 'Escape') {
            this.editingProfileId = null;
            this._renderProfiles();
          }
        });
        listEl.appendChild(row);
        requestAnimationFrame(() => input.focus());
        continue;
      }

      row.innerHTML = `
        <div class="device-row-main">
          <div class="device-avatar">${ICONS.smartphone}</div>
          <div class="device-info">
            <div class="device-name-line">
              <span class="device-name">${escapeHtml(displayName)}</span>
              <span class="badge ${isOnline ? 'badge-online' : 'badge-offline'}">
                <span class="status-dot ${isOnline ? 'is-online' : ''}" style="width:6px;height:6px;"></span>
                ${isOnline ? '在线' : '待重连'}
              </span>
            </div>
            <div class="device-meta">
              <code>${escapeHtml(endpointText)}</code>
              ${profile.model && profile.model !== displayName ? `<span>${escapeHtml(profile.model)}</span>` : ''}
            </div>
          </div>
        </div>
        <div class="device-actions">
          <button type="button" class="btn btn-primary btn-sm" data-act="mirror">
            ${ICONS.play} <span>立即镜像</span>
          </button>
          <button type="button" class="icon-btn" data-act="edit" aria-label="编辑设备名称" data-tooltip="重命名">
            ${ICONS.edit}
          </button>
          <button type="button" class="icon-btn is-danger" data-act="delete" aria-label="删除保存的设备" data-tooltip="移除">
            ${ICONS.trash}
          </button>
        </div>
      `;

      row.querySelector('[data-act="mirror"]').addEventListener('click', async (e) => {
        const btn = e.currentTarget;
        if (isOnline) {
          this.onStartMirror?.({
            mode: 'live',
            serial: profile.serial,
            deviceName: displayName,
          });
          return;
        }
        // Offline saved profile: try reconnecting first
        if (!profile.host || !profile.port) {
          this.toast.warn('该设备当前离线，请通过 USB 或无线调试重新连接');
          return;
        }
        btn.disabled = true;
        try {
          const res = await api.connect({ host: profile.host, port: profile.port, alias: profile.name });
          this.onStartMirror?.({
            mode: 'live',
            serial: res.serial || profile.serial,
            deviceName: displayName,
          });
        } catch (err) {
          this.toast.warn(
            err.message || '自动重连失败，Android 11+ 无线调试端口可能已变更',
            {
              duration: 5000,
              action: {
                label: '打开向导',
                onClick: () => this.onOpenWizard?.({ step: 2, host: profile.host }),
              },
            }
          );
        } finally {
          btn.disabled = false;
        }
      });

      row.querySelector('[data-act="edit"]').addEventListener('click', () => {
        this.editingProfileId = profile.id;
        this._renderProfiles();
      });

      row.querySelector('[data-act="delete"]').addEventListener('click', async () => {
        try {
          await api.deleteProfile(profile.id);
          this.toast.info(`已移除「${displayName}」`);
          this.refreshAll({ silent: true });
        } catch (err) {
          this.toast.error(err.message || '删除设备失败');
        }
      });

      listEl.appendChild(row);
    }
  }

  _renderDiscovered() {
    const listEl = this.rootEl.querySelector('#hub-discovered-list');
    const connectedEndpoints = new Set(this.devices.map((d) => d.serial));

    // Filter out mDNS connect services that are already listed in ADB devices
    const extraMdns = this.mdnsServices.filter((svc) => {
      const ip = svc.addresses?.[0] || svc.host;
      if (!ip || !svc.port) return false;
      if (svc.type === 'connect' && connectedEndpoints.has(`${ip}:${svc.port}`)) {
        return false;
      }
      return true;
    });

    if (this.devices.length === 0 && extraMdns.length === 0) {
      listEl.innerHTML = `
        <div class="empty-state">
          正在局域网中搜寻开启了「无线调试」或 USB-C 连接的 Android 手机…
          <small>也可点击左侧「无线调试配对向导」首次配对，或先进入「演示体验模式」感受完整空间操控</small>
        </div>
      `;
      return;
    }

    listEl.innerHTML = '';

    // 1. Live ADB connected devices (USB & Wi-Fi)
    for (const dev of this.devices) {
      const isUsb = dev.transport === 'usb';
      const isReady = dev.state === 'device';
      const name = dev.model || dev.device || dev.serial;
      const metaParts = [];
      if (dev.androidVersion) metaParts.push(`Android ${dev.androidVersion}`);
      if (typeof dev.battery === 'number') metaParts.push(`电量 ${dev.battery}%`);

      const row = document.createElement('div');
      row.className = 'device-row';
      row.innerHTML = `
        <div class="device-row-main">
          <div class="device-avatar ${isUsb ? 'is-usb' : ''}">
            ${isUsb ? ICONS.usb : ICONS.wifi}
          </div>
          <div class="device-info">
            <div class="device-name-line">
              <span class="device-name">${escapeHtml(name)}</span>
              <span class="badge ${isUsb ? 'badge-usb' : 'badge-online'}">
                ${isUsb ? 'USB-C 有线' : 'Wi-Fi 无线'}
              </span>
              ${!isReady ? `<span class="badge badge-pairing">${dev.state === 'unauthorized' ? '请在手机允许调试' : escapeHtml(dev.state)}</span>` : ''}
            </div>
            <div class="device-meta">
              <code>${escapeHtml(dev.serial)}</code>
              ${metaParts.length ? `<span>${escapeHtml(metaParts.join(' · '))}</span>` : ''}
            </div>
          </div>
        </div>
        <div class="device-actions">
          ${isUsb && isReady ? `
            <button type="button" class="btn btn-secondary btn-sm" data-act="tcpip">
              ${ICONS.wifi} <span>切换为无线连接 (tcpip 5555)</span>
            </button>
          ` : ''}
          ${isReady ? `
            <button type="button" class="btn btn-primary btn-sm" data-act="mirror">
              ${ICONS.play} <span>立即镜像</span>
            </button>
          ` : ''}
          ${!isUsb ? `
            <button type="button" class="icon-btn is-danger" data-act="disconnect" aria-label="断开 ADB 连接" data-tooltip="断开连接">
              ${ICONS.power}
            </button>
          ` : ''}
        </div>
      `;

      row.querySelector('[data-act="mirror"]')?.addEventListener('click', () => {
        this.onStartMirror?.({
          mode: 'live',
          serial: dev.serial,
          deviceName: name,
        });
      });

      row.querySelector('[data-act="tcpip"]')?.addEventListener('click', async (e) => {
        const btn = e.currentTarget;
        btn.disabled = true;
        try {
          const res = await api.enableTcpip(dev.serial, 5555);
          const detectedHost = res.ip || res.host || '';
          const wirelessSerial = res.serial || (detectedHost ? `${detectedHost}:${res.port || 5555}` : '');
          this.toast.success(
            wirelessSerial
              ? `已切换无线调试：${wirelessSerial}，现在可以拔掉数据线！`
              : '已开启 5555 无线调试端口，请通过手机 IP 连接'
          );
          await this.refreshAll({ silent: true });
        } catch (err) {
          this.toast.error(err.message || '切换为无线连接失败');
        } finally {
          btn.disabled = false;
        }
      });

      row.querySelector('[data-act="disconnect"]')?.addEventListener('click', async () => {
        try {
          await api.disconnect(dev.serial);
          this.toast.info(`已断开 ${name}`);
          this.refreshAll({ silent: true });
        } catch (err) {
          this.toast.error(err.message || '断开失败');
        }
      });

      listEl.appendChild(row);
    }

    // 2. Auto-discovered mDNS LAN services
    for (const svc of extraMdns) {
      const ip = svc.addresses?.[0] || svc.host;
      const isPairing = svc.type === 'pairing';
      const label = svc.name ? svc.name.replace(/\._adb-tls-(connect|pairing)\._tcp\.local\.?$/i, '') : ip;

      const row = document.createElement('div');
      row.className = 'device-row';
      row.innerHTML = `
        <div class="device-row-main">
          <div class="device-avatar ${isPairing ? 'is-pairing' : ''}">
            ${isPairing ? ICONS.qr : ICONS.radar}
          </div>
          <div class="device-info">
            <div class="device-name-line">
              <span class="device-name">${escapeHtml(label)}</span>
              <span class="badge ${isPairing ? 'badge-pairing' : 'badge-mdns'}">
                ${isPairing ? '发现待配对手机' : '局域网自动发现'}
              </span>
            </div>
            <div class="device-meta">
              <code>${escapeHtml(`${ip}:${svc.port}`)}</code>
            </div>
          </div>
        </div>
        <div class="device-actions">
          ${isPairing ? `
            <button type="button" class="btn btn-secondary btn-sm" data-act="open-pair">
              ${ICONS.qr} <span>输入配对码</span>
            </button>
          ` : `
            <button type="button" class="btn btn-primary btn-sm" data-act="connect-mirror">
              ${ICONS.play} <span>连接并镜像</span>
            </button>
          `}
        </div>
      `;

      row.querySelector('[data-act="open-pair"]')?.addEventListener('click', () => {
        this.onOpenWizard?.({ step: 1, host: ip, port: svc.port });
      });

      row.querySelector('[data-act="connect-mirror"]')?.addEventListener('click', async (e) => {
        const btn = e.currentTarget;
        btn.disabled = true;
        try {
          const res = await api.connect({ host: ip, port: svc.port });
          this.onStartMirror?.({
            mode: 'live',
            serial: res.serial || `${ip}:${svc.port}`,
            deviceName: res.device?.model || label,
          });
        } catch (err) {
          this.toast.warn(err.message || '该手机可能需要先完成 6 位配对码配对', {
            action: {
              label: '去配对',
              onClick: () => this.onOpenWizard?.({ step: 1, host: ip }),
            },
          });
        } finally {
          btn.disabled = false;
        }
      });

      listEl.appendChild(row);
    }
  }
}
