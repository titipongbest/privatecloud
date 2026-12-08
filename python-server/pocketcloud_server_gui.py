"""
PocketCloud Server Desktop GUI (Windows / Linux / macOS).
Full feature parity with Android PocketCloud Server:
- Pick any folder on PC to share as Private Cloud
- Start / Stop HTTPS (TLS 1.3/1.2) + Cloud ID E2EE PFS Server
- Live scannable QR Code (pocketcloud://connect?url=...&pin=...&name=...&cid=...&fp=...)
- Copy Cloud ID, PIN, HTTPS LAN URLs, and full connection link
- Regenerate 8-digit PIN & 6-char Cloud ID
- Read/Write toggle, Port, Device Name, Optional Custom Relay Server
- Live connection count, transferred bytes, self-diagnostics, and scrolling activity log
"""
from __future__ import annotations

import os
import subprocess
import sys
import threading
import tkinter as tk
from tkinter import filedialog, messagebox, scrolledtext, ttk
from typing import Optional

import qrcode
from PIL import Image, ImageTk

from pocketcloud_server_core import (
    APP_CREDIT,
    APP_VERSION,
    DEFAULT_PORT,
    ServerConfig,
    format_cloud_code_display,
    format_file_size,
    format_short_fingerprint,
    generate_cloud_code,
    generate_strong_pin,
    load_config,
    save_config,
)
from pocketcloud_server_net import PocketCloudServerController, ServerRuntimeState


class PocketCloudServerApp:
    def __init__(self, root: tk.Tk):
        self.root = root
        self.root.title(f"PocketCloud Server (PC) v{APP_VERSION} — {APP_CREDIT}")
        self.root.geometry("980x760")
        self.root.minsize(820, 640)
        self.root.configure(bg="#F1F5F9")

        self.config: ServerConfig = load_config()
        self.controller = PocketCloudServerController(
            config=self.config,
            on_state_change=self._schedule_state_refresh,
            on_log=self._schedule_log_append,
        )

        self._qr_photo: Optional[ImageTk.PhotoImage] = None
        self._last_qr_link: str = ""
        self._refresh_pending = False

        self._build_styles()
        self._build_ui()
        self.controller.refresh_network_urls()
        self._render_state(self.controller.state)

        self.root.protocol("WM_DELETE_WINDOW", self._on_close)

    def _build_styles(self) -> None:
        style = ttk.Style()
        try:
            if "vista" in style.theme_names():
                style.theme_use("vista")
            elif "clam" in style.theme_names():
                style.theme_use("clam")
        except Exception:
            pass
        style.configure("Card.TFrame", background="#FFFFFF")
        style.configure("CardTitle.TLabel", background="#FFFFFF", foreground="#0F172A", font=("Segoe UI", 11, "bold"))
        style.configure("CardSub.TLabel", background="#FFFFFF", foreground="#475569", font=("Segoe UI", 9))
        style.configure("Bg.TFrame", background="#F1F5F9")

    def _build_ui(self) -> None:
        # Top Hero Status Banner
        self.hero_frame = tk.Frame(self.root, bg="#1E293B", padx=20, pady=14)
        self.hero_frame.pack(fill=tk.X)

        hero_top = tk.Frame(self.hero_frame, bg="#1E293B")
        hero_top.pack(fill=tk.X)
        self.hero_top = hero_top

        hero_left = tk.Frame(hero_top, bg="#1E293B")
        hero_left.pack(side=tk.LEFT, fill=tk.X, expand=True)
        self.hero_left = hero_left

        self.status_title_var = tk.StringVar(value="เซิร์ฟเวอร์ปิดอยู่")
        self.status_sub_var = tk.StringVar(value="ขั้นตอนที่ 1: เลือกโฟลเดอร์ที่จะแชร์ แล้วกดเปิดคลาวด์เซิร์ฟเวอร์")
        self.security_badge_var = tk.StringVar(value="")
        self.diag_var = tk.StringVar(value="")

        self.status_title_lbl = tk.Label(
            hero_left,
            textvariable=self.status_title_var,
            bg="#1E293B",
            fg="#FFFFFF",
            font=("Segoe UI", 15, "bold"),
            anchor="w",
        )
        self.status_title_lbl.pack(fill=tk.X)

        self.status_sub_lbl = tk.Label(
            hero_left,
            textvariable=self.status_sub_var,
            bg="#1E293B",
            fg="#CBD5E1",
            font=("Segoe UI", 9),
            anchor="w",
        )
        self.status_sub_lbl.pack(fill=tk.X, pady=(2, 0))

        self.toggle_btn = tk.Button(
            hero_top,
            text="▶  เปิดคลาวด์เซิร์ฟเวอร์",
            command=self._toggle_server,
            bg="#0D9488",
            fg="#FFFFFF",
            activebackground="#0F766E",
            activeforeground="#FFFFFF",
            font=("Segoe UI", 11, "bold"),
            relief=tk.FLAT,
            padx=18,
            pady=10,
            cursor="hand2",
        )
        self.toggle_btn.pack(side=tk.RIGHT, padx=(12, 0))

        self.security_lbl = tk.Label(
            self.hero_frame,
            textvariable=self.security_badge_var,
            bg="#0F172A",
            fg="#A7F3D0",
            font=("Consolas", 9),
            anchor="w",
            padx=10,
            pady=4,
        )
        self.security_lbl.pack(fill=tk.X, pady=(8, 0))

        self.diag_lbl = tk.Label(
            self.hero_frame,
            textvariable=self.diag_var,
            bg="#0F172A",
            fg="#E2E8F0",
            font=("Segoe UI", 9),
            anchor="w",
            padx=10,
            pady=4,
        )
        self.diag_lbl.pack(fill=tk.X, pady=(4, 0))

        # Main 2-column content area
        body = tk.Frame(self.root, bg="#F1F5F9", padx=14, pady=12)
        body.pack(fill=tk.BOTH, expand=True)
        body.columnconfigure(0, weight=1)
        body.columnconfigure(1, weight=1)
        body.rowconfigure(1, weight=1)

        # ---- Left Column: Folder + Settings ----
        left_col = tk.Frame(body, bg="#F1F5F9")
        left_col.grid(row=0, column=0, rowspan=2, sticky="nsew", padx=(0, 8))

        # Folder Card
        folder_card = tk.Frame(left_col, bg="#FFFFFF", bd=1, relief=tk.SOLID, padx=14, pady=12)
        folder_card.pack(fill=tk.X, pady=(0, 10))
        tk.Label(folder_card, text="โฟลเดอร์ที่แชร์เป็นคลาวด์", bg="#FFFFFF", fg="#0F172A", font=("Segoe UI", 11, "bold")).pack(anchor="w")

        self.folder_var = tk.StringVar(value=self.config.folder_path or "ยังไม่ได้เลือกโฟลเดอร์")
        tk.Label(
            folder_card,
            textvariable=self.folder_var,
            bg="#F8FAFC",
            fg="#0F172A",
            font=("Consolas", 9),
            anchor="w",
            padx=8,
            pady=6,
            relief=tk.GROOVE,
        ).pack(fill=tk.X, pady=(6, 8))

        fbtn_row = tk.Frame(folder_card, bg="#FFFFFF")
        fbtn_row.pack(fill=tk.X)
        ttk.Button(fbtn_row, text="เลือกโฟลเดอร์ในเครื่อง...", command=self._pick_folder).pack(side=tk.LEFT)
        ttk.Button(fbtn_row, text="เปิดโฟลเดอร์", command=self._open_shared_folder).pack(side=tk.LEFT, padx=(8, 0))

        # Settings Card
        set_card = tk.Frame(left_col, bg="#FFFFFF", bd=1, relief=tk.SOLID, padx=14, pady=12)
        set_card.pack(fill=tk.BOTH, expand=True)
        tk.Label(set_card, text="ตั้งค่าเซิร์ฟเวอร์และความปลอดภัย", bg="#FFFFFF", fg="#0F172A", font=("Segoe UI", 11, "bold")).pack(anchor="w", pady=(0, 8))

        form = tk.Frame(set_card, bg="#FFFFFF")
        form.pack(fill=tk.X)
        form.columnconfigure(1, weight=1)

        self.device_name_var = tk.StringVar(value=self.config.device_name)
        self.port_var = tk.StringVar(value=str(self.config.port))
        self.pin_var = tk.StringVar(value=self.config.access_pin)
        self.allow_write_var = tk.BooleanVar(value=self.config.allow_write)
        self.relay_enabled_var = tk.BooleanVar(value=self.config.relay_enabled)
        self.relay_url_var = tk.StringVar(value=self.config.relay_url)
        self.relay_room_var = tk.StringVar(value=self.config.relay_room_id)

        tk.Label(form, text="ชื่อเครื่อง Server:", bg="#FFFFFF").grid(row=0, column=0, sticky="w", pady=4)
        ttk.Entry(form, textvariable=self.device_name_var).grid(row=0, column=1, sticky="ew", padx=(8, 0), pady=4)

        tk.Label(form, text="พอร์ต HTTPS:", bg="#FFFFFF").grid(row=1, column=0, sticky="w", pady=4)
        ttk.Entry(form, textvariable=self.port_var, width=12).grid(row=1, column=1, sticky="w", padx=(8, 0), pady=4)

        tk.Label(form, text="รหัส PIN (แนะนำ 8 หลัก):", bg="#FFFFFF").grid(row=2, column=0, sticky="w", pady=4)
        pin_row = tk.Frame(form, bg="#FFFFFF")
        pin_row.grid(row=2, column=1, sticky="ew", padx=(8, 0), pady=4)
        ttk.Entry(pin_row, textvariable=self.pin_var).pack(side=tk.LEFT, fill=tk.X, expand=True)
        ttk.Button(pin_row, text="สุ่ม PIN ใหม่", command=self._regen_pin).pack(side=tk.LEFT, padx=(6, 0))

        ttk.Checkbutton(
            set_card,
            text="อนุญาตให้อัปโหลด / สร้างโฟลเดอร์ / เปลี่ยนชื่อ / ลบไฟล์ (Read + Write)",
            variable=self.allow_write_var,
        ).pack(anchor="w", pady=(8, 4))

        ttk.Separator(set_card, orient=tk.HORIZONTAL).pack(fill=tk.X, pady=8)

        ttk.Checkbutton(
            set_card,
            text="ใช้ Custom Relay Server ส่วนตัว (ตัวเลือกเสริม)",
            variable=self.relay_enabled_var,
        ).pack(anchor="w")

        relay_form = tk.Frame(set_card, bg="#FFFFFF")
        relay_form.pack(fill=tk.X, pady=(4, 6))
        relay_form.columnconfigure(1, weight=1)
        tk.Label(relay_form, text="Relay URL:", bg="#FFFFFF").grid(row=0, column=0, sticky="w", pady=3)
        ttk.Entry(relay_form, textvariable=self.relay_url_var).grid(row=0, column=1, sticky="ew", padx=(8, 0), pady=3)
        tk.Label(relay_form, text="Room ID:", bg="#FFFFFF").grid(row=1, column=0, sticky="w", pady=3)
        ttk.Entry(relay_form, textvariable=self.relay_room_var).grid(row=1, column=1, sticky="ew", padx=(8, 0), pady=3)

        save_row = tk.Frame(set_card, bg="#FFFFFF")
        save_row.pack(fill=tk.X, pady=(6, 0))
        ttk.Button(save_row, text="บันทึกการตั้งค่า", command=self._save_settings).pack(side=tk.LEFT)
        ttk.Button(save_row, text="รีเฟรชเครือข่าย", command=self._refresh_network).pack(side=tk.LEFT, padx=(8, 0))

        # ---- Right Column: Connection Info + QR Code + Activity Log ----
        right_col = tk.Frame(body, bg="#F1F5F9")
        right_col.grid(row=0, column=1, rowspan=2, sticky="nsew", padx=(8, 0))

        conn_card = tk.Frame(right_col, bg="#FFFFFF", bd=1, relief=tk.SOLID, padx=14, pady=12)
        conn_card.pack(fill=tk.X, pady=(0, 10))
        tk.Label(conn_card, text="ข้อมูลเชื่อมต่อ & QR Code (สแกนจากมือถือ Client)", bg="#FFFFFF", fg="#0F172A", font=("Segoe UI", 11, "bold")).pack(anchor="w", pady=(0, 8))

        conn_split = tk.Frame(conn_card, bg="#FFFFFF")
        conn_split.pack(fill=tk.X)

        info_side = tk.Frame(conn_split, bg="#FFFFFF")
        info_side.pack(side=tk.LEFT, fill=tk.BOTH, expand=True, padx=(0, 10))

        self.cloud_id_var = tk.StringVar(value=format_cloud_code_display(self.config.cloud_code))
        self.cloud_status_var = tk.StringVar(value="รอเปิดเซิร์ฟเวอร์")
        self.display_pin_var = tk.StringVar(value=self.config.access_pin)
        self.lan_url_var = tk.StringVar(value="กำลังตรวจสอบ IP...")

        tk.Label(info_side, text="รหัส Cloud ID (เชื่อมข้าม Wi-Fi / 4G / 5G):", bg="#FFFFFF", fg="#475569", font=("Segoe UI", 9)).pack(anchor="w")
        cid_row = tk.Frame(info_side, bg="#FFFFFF")
        cid_row.pack(fill=tk.X, pady=(2, 2))
        tk.Label(cid_row, textvariable=self.cloud_id_var, bg="#FFFFFF", fg="#0F766E", font=("Consolas", 18, "bold")).pack(side=tk.LEFT)
        ttk.Button(cid_row, text="คัดลอก", width=8, command=lambda: self._copy_text(self.cloud_id_var.get(), "คัดลอกรหัส Cloud ID แล้ว")).pack(side=tk.LEFT, padx=(8, 4))
        ttk.Button(cid_row, text="สุ่มใหม่", width=8, command=self._regen_cloud_code).pack(side=tk.LEFT)

        tk.Label(info_side, textvariable=self.cloud_status_var, bg="#FFFFFF", fg="#334155", font=("Segoe UI", 8), wraplength=270, justify=tk.LEFT).pack(anchor="w", pady=(0, 8))

        tk.Label(info_side, text="รหัส PIN เข้าใช้งาน:", bg="#FFFFFF", fg="#475569", font=("Segoe UI", 9)).pack(anchor="w")
        dpin_row = tk.Frame(info_side, bg="#FFFFFF")
        dpin_row.pack(fill=tk.X, pady=(2, 8))
        tk.Label(dpin_row, textvariable=self.display_pin_var, bg="#FFFFFF", fg="#0F172A", font=("Consolas", 15, "bold")).pack(side=tk.LEFT)
        ttk.Button(dpin_row, text="คัดลอก PIN", command=lambda: self._copy_text(self.config.access_pin, "คัดลอกรหัส PIN แล้ว")).pack(side=tk.LEFT, padx=(8, 0))

        tk.Label(info_side, text="ที่อยู่ Direct HTTPS (Wi-Fi/LAN เดียวกัน):", bg="#FFFFFF", fg="#475569", font=("Segoe UI", 9)).pack(anchor="w")
        tk.Label(info_side, textvariable=self.lan_url_var, bg="#F8FAFC", fg="#0F172A", font=("Consolas", 9), anchor="w", justify=tk.LEFT, padx=6, pady=4, relief=tk.GROOVE).pack(fill=tk.X, pady=(2, 8))

        link_btns = tk.Frame(info_side, bg="#FFFFFF")
        link_btns.pack(fill=tk.X)
        ttk.Button(link_btns, text="คัดลอกลิงก์เชื่อมต่อเต็ม (มี TLS Pin)", command=self._copy_connection_link).pack(side=tk.LEFT)

        # QR side
        qr_side = tk.Frame(conn_split, bg="#FFFFFF")
        qr_side.pack(side=tk.RIGHT, anchor="n")
        self.qr_label = tk.Label(qr_side, bg="#FFFFFF", bd=1, relief=tk.SOLID)
        self.qr_label.pack()
        tk.Label(qr_side, text="สแกนด้วยแอป Client", bg="#FFFFFF", fg="#64748B", font=("Segoe UI", 8)).pack(pady=(4, 0))

        # Activity Log Card
        log_card = tk.Frame(right_col, bg="#FFFFFF", bd=1, relief=tk.SOLID, padx=14, pady=10)
        log_card.pack(fill=tk.BOTH, expand=True)
        log_hdr = tk.Frame(log_card, bg="#FFFFFF")
        log_hdr.pack(fill=tk.X, pady=(0, 6))
        tk.Label(log_hdr, text="บันทึกการทำงาน (Live Log)", bg="#FFFFFF", fg="#0F172A", font=("Segoe UI", 10, "bold")).pack(side=tk.LEFT)
        ttk.Button(log_hdr, text="ล้าง Log", command=self._clear_logs).pack(side=tk.RIGHT)

        self.log_box = scrolledtext.ScrolledText(
            log_card,
            height=12,
            bg="#0F172A",
            fg="#E2E8F0",
            font=("Consolas", 9),
            state=tk.DISABLED,
            wrap=tk.WORD,
        )
        self.log_box.pack(fill=tk.BOTH, expand=True)

        # Bottom Footer Bar (Version & Credit)
        footer = tk.Frame(self.root, bg="#E2E8F0", padx=14, pady=5)
        footer.pack(fill=tk.X, side=tk.BOTTOM)
        tk.Label(
            footer,
            text=f"PocketCloud Server (PC) v{APP_VERSION} • {APP_CREDIT}",
            bg="#E2E8F0",
            fg="#334155",
            font=("Segoe UI", 9, "bold"),
        ).pack(side=tk.RIGHT)
        tk.Label(
            footer,
            text="Direct HTTPS (TLS 1.3/1.2) + Cloud ID (E2EE + PFS)",
            bg="#E2E8F0",
            fg="#64748B",
            font=("Segoe UI", 8),
        ).pack(side=tk.LEFT)

    # -----------------------------------------------------------------------
    # UI Actions
    # -----------------------------------------------------------------------

    def _pick_folder(self) -> None:
        chosen = filedialog.askdirectory(
            title="เลือกโฟลเดอร์บน PC ที่ต้องการแชร์เป็นคลาวด์",
            initialdir=self.config.folder_path or os.path.expanduser("~"),
        )
        if not chosen:
            return
        self.config.folder_path = chosen
        save_config(self.config)
        self.folder_var.set(chosen)
        self.controller.log(f"เลือกโฟลเดอร์ที่แชร์: {chosen}")
        if self.controller.state.is_running:
            self._restart_server()
        else:
            self._render_state(self.controller.state)

    def _open_shared_folder(self) -> None:
        folder = self.config.folder_path
        if not folder or not os.path.isdir(folder):
            messagebox.showinfo("ยังไม่ได้เลือกโฟลเดอร์", "กรุณาเลือกโฟลเดอร์ที่ต้องการแชร์ก่อนครับ")
            return
        try:
            if os.name == "nt":
                os.startfile(folder)  # type: ignore[attr-defined]
            elif sys.platform == "darwin":
                subprocess.Popen(["open", folder])
            else:
                subprocess.Popen(["xdg-open", folder])
        except Exception as exc:
            messagebox.showerror("เปิดโฟลเดอร์ไม่สำเร็จ", str(exc))

    def _toggle_server(self) -> None:
        if self.controller.state.is_running:
            threading.Thread(target=self.controller.stop, daemon=True).start()
        else:
            if not self.config.folder_path or not os.path.isdir(self.config.folder_path):
                self._pick_folder()
                if not self.config.folder_path or not os.path.isdir(self.config.folder_path):
                    return
            self._apply_form_to_config(silent=True)

            def _start_worker() -> None:
                try:
                    self.controller.start()
                except Exception as exc:
                    self.root.after(0, lambda m=str(exc): messagebox.showerror("เปิดเซิร์ฟเวอร์ไม่สำเร็จ", m))

            threading.Thread(target=_start_worker, daemon=True).start()

    def _restart_server(self) -> None:
        def _worker() -> None:
            self.controller.stop()
            try:
                self.controller.start()
            except Exception as exc:
                self.root.after(0, lambda m=str(exc): messagebox.showerror("รีสตาร์ทเซิร์ฟเวอร์ไม่สำเร็จ", m))

        threading.Thread(target=_worker, daemon=True).start()

    def _apply_form_to_config(self, silent: bool = False) -> bool:
        name = self.device_name_var.get().strip() or self.config.device_name
        try:
            port = int(self.port_var.get().strip())
            if not (1024 <= port <= 65535):
                raise ValueError
        except ValueError:
            if not silent:
                messagebox.showwarning("พอร์ตไม่ถูกต้อง", "กรุณากรอกพอร์ตระหว่าง 1024 ถึง 65535")
            return False

        self.config.device_name = name
        self.config.port = port
        self.config.access_pin = self.pin_var.get().strip()
        self.config.allow_write = bool(self.allow_write_var.get())
        self.config.relay_enabled = bool(self.relay_enabled_var.get())
        self.config.relay_url = self.relay_url_var.get().strip()
        self.config.relay_room_id = self.relay_room_var.get().strip() or self.config.relay_room_id
        save_config(self.config)
        self.display_pin_var.set(self.config.access_pin or "(ไม่ได้ตั้ง PIN)")
        return True

    def _save_settings(self) -> None:
        if not self._apply_form_to_config(silent=False):
            return
        self.controller.log("บันทึกการตั้งค่าแล้ว")
        self._update_qr_code(force=True)
        if self.controller.state.is_running:
            self._restart_server()
        else:
            self._render_state(self.controller.state)

    def _regen_pin(self) -> None:
        new_pin = generate_strong_pin(8)
        self.pin_var.set(new_pin)
        self.config.access_pin = new_pin
        save_config(self.config)
        self.display_pin_var.set(new_pin)
        self.controller.log("สุ่มรหัส PIN ใหม่ (8 หลัก) แล้ว")
        self._update_qr_code(force=True)

    def _regen_cloud_code(self) -> None:
        new_code = generate_cloud_code(6)
        self.config.cloud_code = new_code
        save_config(self.config)
        self.cloud_id_var.set(format_cloud_code_display(new_code))
        self.controller.log(f"สุ่มรหัส Cloud ID ใหม่: {format_cloud_code_display(new_code)}")
        self._update_qr_code(force=True)
        if self.controller.state.is_running:
            self._restart_server()

    def _refresh_network(self) -> None:
        self.controller.refresh_network_urls()
        self._update_qr_code(force=True)
        self.controller.log("รีเฟรชรายการ IP เครือข่ายแล้ว")

    def _copy_text(self, text: str, toast: str) -> None:
        self.root.clipboard_clear()
        self.root.clipboard_append(text)
        self.controller.log(toast)

    def _copy_connection_link(self) -> None:
        link = self.controller.build_current_connection_link()
        self._copy_text(link, "คัดลอกลิงก์เชื่อมต่อ (พร้อม TLS Pin) แล้ว — วางในแอป Client ได้เลย")

    def _clear_logs(self) -> None:
        self.log_box.configure(state=tk.NORMAL)
        self.log_box.delete("1.0", tk.END)
        self.log_box.configure(state=tk.DISABLED)

    # -----------------------------------------------------------------------
    # Reactive State & QR Rendering
    # -----------------------------------------------------------------------

    def _schedule_state_refresh(self, _st: ServerRuntimeState) -> None:
        if self._refresh_pending:
            return
        self._refresh_pending = True
        try:
            self.root.after(60, self._do_state_refresh)
        except Exception:
            self._refresh_pending = False

    def _do_state_refresh(self) -> None:
        self._refresh_pending = False
        self._render_state(self.controller.state)

    def _render_state(self, st: ServerRuntimeState) -> None:
        bg = "#0F766E" if st.is_running else "#1E293B"
        for w in (self.hero_frame, self.hero_top, self.hero_left, self.status_title_lbl, self.status_sub_lbl):
            w.configure(bg=bg)

        if st.is_running:
            self.status_title_var.set("เซิร์ฟเวอร์ออนไลน์")
            self.status_sub_var.set(
                f"เชื่อมต่อ {st.active_connections} เครื่อง  |  รับ-ส่งแล้ว {format_file_size(st.bytes_transferred)}  |  พอร์ต {st.actual_port}"
            )
            self.toggle_btn.configure(text="■  ปิดเซิร์ฟเวอร์", bg="#DC2626", activebackground="#B91C1C")
        else:
            self.status_title_var.set("เซิร์ฟเวอร์ปิดอยู่")
            if self.config.folder_path:
                folder_name = os.path.basename(self.config.folder_path.rstrip("/\\")) or self.config.folder_path
                self.status_sub_var.set(f'พร้อมแชร์โฟลเดอร์ "{folder_name}" กดปุ่มด้านขวาเพื่อเปิดใช้งาน')
            else:
                self.status_sub_var.set("ขั้นตอนที่ 1: เลือกโฟลเดอร์ที่จะแชร์ แล้วกดเปิดคลาวด์เซิร์ฟเวอร์")
            self.toggle_btn.configure(text="▶  เปิดคลาวด์เซิร์ฟเวอร์", bg="#0D9488", activebackground="#0F766E")

        fp_short = format_short_fingerprint(st.tls_cert_sha256)
        self.security_badge_var.set(f"✔ เข้ารหัสเต็มรูปแบบ: HTTPS TLS 1.3/1.2 + E2EE PFS  •  Pin: {fp_short}")
        self.diag_var.set(st.diagnostic_text if st.is_running and st.diagnostic_text else "พร้อมรองรับ Android Client, BestSpace (SAF) และ Windows Client")

        self.cloud_id_var.set(format_cloud_code_display(self.config.cloud_code))
        self.cloud_status_var.set(st.cloud_status)
        self.display_pin_var.set(self.config.access_pin or "(ไม่ได้ตั้ง PIN)")
        self.lan_url_var.set("\n".join(st.local_urls) if st.local_urls else f"https://127.0.0.1:{st.actual_port or self.config.port}")
        self._update_qr_code(force=False)

    def _update_qr_code(self, force: bool = False) -> None:
        link = self.controller.build_current_connection_link()
        if not force and link == self._last_qr_link:
            return
        self._last_qr_link = link
        try:
            qr = qrcode.QRCode(border=2, box_size=5)
            qr.add_data(link)
            qr.make(fit=True)
            img = qr.make_image(fill_color="#0F172A", back_color="#FFFFFF").convert("RGB")
            img = img.resize((190, 190), Image.Resampling.NEAREST)
            self._qr_photo = ImageTk.PhotoImage(img)
            self.qr_label.configure(image=self._qr_photo)
        except Exception:
            pass

    def _schedule_log_append(self, line: str) -> None:
        try:
            self.root.after(0, lambda text=line: self._append_log(text))
        except Exception:
            pass

    def _append_log(self, line: str) -> None:
        self.log_box.configure(state=tk.NORMAL)
        self.log_box.insert(tk.END, line + "\n")
        self.log_box.see(tk.END)
        self.log_box.configure(state=tk.DISABLED)

    def _on_close(self) -> None:
        try:
            self.controller.stop()
        except Exception:
            pass
        self.root.destroy()


def run_gui() -> None:
    root = tk.Tk()
    PocketCloudServerApp(root)
    root.mainloop()
