"""
PocketCloud Client Desktop GUI (Windows / Linux / macOS) using tkinter + ttk + Pillow.
Connects to Android PocketCloud Server over Wi-Fi/LAN, Hotspot, Tailscale, Custom Relay,
or Zero-Config 6-Character Cloud ID (E2EE AES-256-GCM).
"""
from __future__ import annotations

import datetime
import io
import json
import os
import platform
import shutil
import subprocess
import tempfile
import threading
import tkinter as tk
from tkinter import filedialog, messagebox, simpledialog, ttk
from typing import Dict, List, Optional

from PIL import Image, ImageTk

from pocketcloud_api import CloudApiClient, CloudItem, ServerInfo
from pocketcloud_protocol import (
    APP_CREDIT,
    APP_VERSION,
    CloudAuthError,
    DiscoveredServer,
    LocalLoopbackHttpBridge,
    connect_via_cloud_code,
    discover_servers,
    format_cloud_code_display,
    format_file_size,
    get_local_ipv4_address,
    is_likely_cloud_code,
    normalize_base_url,
    normalize_cloud_code,
    parse_connection_link,
)
from pocketcloud_webdav import (
    WindowsDriveMounter,
    apply_windows_4gb_limit,
    cleanup_stale_pocketcloud_drives,
    get_windows_webdav_limit_bytes,
    is_windows_4gb_limit_enabled,
    list_available_drive_letters,
)


def _saved_servers_path() -> str:
    if platform.system() == "Windows":
        base = os.environ.get("APPDATA") or os.path.expanduser("~")
        folder = os.path.join(base, "PocketCloud")
    else:
        folder = os.path.join(os.path.expanduser("~"), ".pocketcloud")
    os.makedirs(folder, exist_ok=True)
    return os.path.join(folder, "saved_servers.json")


def _load_saved_servers() -> List[dict]:
    path = _saved_servers_path()
    if not os.path.exists(path):
        return []
    try:
        with open(path, "r", encoding="utf-8") as f:
            data = json.load(f)
            return data if isinstance(data, list) else []
    except Exception:
        return []


def _save_server_entry(entry: dict) -> List[dict]:
    current = _load_saved_servers()
    filtered = [
        s
        for s in current
        if s.get("address", "").lower() != entry.get("address", "").lower()
        and not (
            entry.get("cloudId")
            and s.get("cloudId", "").upper() == entry.get("cloudId", "").upper()
        )
    ]
    updated = ([entry] + filtered)[:12]
    try:
        with open(_saved_servers_path(), "w", encoding="utf-8") as f:
            json.dump(updated, f, ensure_ascii=False, indent=2)
    except Exception:
        pass
    return updated


def _is_image_item(item: CloudItem) -> bool:
    if item.mime_type.lower().startswith("image/"):
        return True
    ext = os.path.splitext(item.name)[1].lower()
    return ext in {".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp"}


def _is_text_item(item: CloudItem) -> bool:
    if item.mime_type.lower().startswith("text/") or item.mime_type in (
        "application/json",
        "application/xml",
    ):
        return True
    ext = os.path.splitext(item.name)[1].lower()
    return ext in {
        ".txt", ".md", ".json", ".xml", ".log", ".csv", ".py", ".kt", ".java",
        ".js", ".ts", ".html", ".css", ".yml", ".yaml", ".sh", ".bat", ".ini",
    }


def _open_with_os_default(file_path: str) -> None:
    system = platform.system()
    if system == "Windows":
        os.startfile(file_path)  # type: ignore[attr-defined]
    elif system == "Darwin":
        subprocess.Popen(["open", file_path])
    else:
        subprocess.Popen(["xdg-open", file_path])


class PocketCloudDesktopApp:
    def __init__(self, root: tk.Tk):
        self.root = root
        self.root.title(f"PocketCloud Client v{APP_VERSION} — {APP_CREDIT}")
        self.root.geometry("1100x720")
        self.root.minsize(860, 580)
        self.root.configure(bg="#F8FAFC")

        self.api_client: Optional[CloudApiClient] = None
        self.tunnel_bridge: Optional[LocalLoopbackHttpBridge] = None
        self.server_info: Optional[ServerInfo] = None
        self.connection_mode: str = ""
        self.current_path: str = ""
        self.all_items: List[CloudItem] = []
        self.item_by_iid: Dict[str, CloudItem] = {}
        self.discovered: List[DiscoveredServer] = []
        self.saved_servers: List[dict] = _load_saved_servers()
        self._scan_stop = threading.Event()
        self._preview_photo: Optional[ImageTk.PhotoImage] = None
        self.auto_clear_cache_var = tk.BooleanVar(value=True)
        self.auto_mount_drive_var = tk.BooleanVar(value=True)
        avail_letters = list_available_drive_letters()
        self.drive_letter_var = tk.StringVar(value=avail_letters[0] if avail_letters else "P:")
        self.drive_mounter = WindowsDriveMounter()
        self._prompted_4gb_once = False
        self._active_cleanup_thread: Optional[threading.Thread] = None

        self._setup_style()
        self._build_ui()
        self.root.protocol("WM_DELETE_WINDOW", self._on_close)

        # Clean up any stale PocketCloud virtual drive left behind from a previous crash or sleep
        def _startup_sweep() -> None:
            removed = cleanup_stale_pocketcloud_drives()
            if removed:
                try:
                    self.root.after(0, self._refresh_drive_letters)
                except Exception:
                    pass

        threading.Thread(target=_startup_sweep, daemon=True).start()

        # Pre-fill last connected server if available
        if self.saved_servers:
            last = self.saved_servers[0]
            self.address_var.set(last.get("address", ""))
            self.pin_var.set(last.get("pin", ""))

        self._refresh_saved_list()
        self.start_discovery()

    def _setup_style(self) -> None:
        style = ttk.Style()
        try:
            if "vista" in style.theme_names():
                style.theme_use("vista")
            elif "clam" in style.theme_names():
                style.theme_use("clam")
        except Exception:
            pass
        font_family = "Segoe UI" if platform.system() == "Windows" else "DejaVu Sans"
        style.configure(".", font=(font_family, 10))
        style.configure("Title.TLabel", font=(font_family, 14, "bold"), foreground="#0F172A")
        style.configure("Sub.TLabel", font=(font_family, 9), foreground="#475569")
        style.configure("Card.TFrame", background="#FFFFFF")
        style.configure("Accent.TButton", font=(font_family, 10, "bold"))
        style.configure("Treeview", rowheight=28, font=(font_family, 10))
        style.configure("Treeview.Heading", font=(font_family, 10, "bold"))

    def _build_ui(self) -> None:
        # Top Header Bar
        header = ttk.Frame(self.root, padding=(14, 10))
        header.pack(fill=tk.X)

        title_col = ttk.Frame(header)
        title_col.pack(side=tk.LEFT)
        ttk.Label(title_col, text=f"PocketCloud Client v{APP_VERSION}", style="Title.TLabel").pack(anchor=tk.W)
        local_ip = get_local_ipv4_address() or "-"
        self.header_sub = ttk.Label(
            title_col,
            text=f"IP เครื่องนี้: {local_ip} • เชื่อมต่อได้ทั้ง Wi-Fi เดียวกันและข้ามเน็ต 4G/5G ด้วยรหัส Cloud ID",
            style="Sub.TLabel",
        )
        self.header_sub.pack(anchor=tk.W)

        self.disconnect_btn = ttk.Button(
            header, text="ตัดการเชื่อมต่อ", command=self.disconnect, state=tk.DISABLED
        )
        self.disconnect_btn.pack(side=tk.RIGHT, padx=(8, 0))

        self.auto_clear_chk = ttk.Checkbutton(
            header,
            text="ล้างแคชเมื่อตัดการเชื่อมต่อ",
            variable=self.auto_clear_cache_var,
        )
        self.auto_clear_chk.pack(side=tk.RIGHT, padx=(6, 4))

        self.auto_mount_chk = ttk.Checkbutton(
            header,
            text="เมาท์ไดรฟ์อัตโนมัติ",
            variable=self.auto_mount_drive_var,
        )
        self.auto_mount_chk.pack(side=tk.RIGHT, padx=(6, 4))

        self.conn_badge = ttk.Label(header, text="ยังไม่เชื่อมต่อ", style="Sub.TLabel")
        self.conn_badge.pack(side=tk.RIGHT, padx=8)

        ttk.Separator(self.root, orient=tk.HORIZONTAL).pack(fill=tk.X)

        # Main Container (switches between Connect View and Browser View)
        self.main_container = ttk.Frame(self.root, padding=12)
        self.main_container.pack(fill=tk.BOTH, expand=True)

        self._build_connect_view()
        self._build_browser_view()
        self._show_connect_view()

        # Bottom Status + Progress Bar + Version/Credit
        bottom = ttk.Frame(self.root, padding=(12, 6))
        bottom.pack(fill=tk.X, side=tk.BOTTOM)
        self.status_var = tk.StringVar(value="พร้อมใช้งาน — สแกนหาเครื่อง Server อัตโนมัติหรือกรอกรหัส Cloud ID 6 หลัก")
        ttk.Label(bottom, textvariable=self.status_var, style="Sub.TLabel").pack(side=tk.LEFT)
        ttk.Label(
            bottom,
            text=f"v{APP_VERSION} • {APP_CREDIT}",
            style="Sub.TLabel",
        ).pack(side=tk.RIGHT, padx=(12, 0))
        self.progress = ttk.Progressbar(bottom, mode="determinate", length=200)
        self.progress.pack(side=tk.RIGHT, padx=(10, 0))

    def _build_connect_view(self) -> None:
        self.connect_frame = ttk.Frame(self.main_container)

        # Left column: Connect Form
        left = ttk.LabelFrame(self.connect_frame, text="เชื่อมต่อเครื่อง PocketCloud Server", padding=16)
        left.pack(side=tk.LEFT, fill=tk.BOTH, expand=True, padx=(0, 8))

        ttk.Label(left, text="รหัส Cloud ID (เช่น K7M-9P2) หรือ Server URL (http://192.168.x.x:8080):").pack(anchor=tk.W)
        self.address_var = tk.StringVar()
        self.address_entry = ttk.Entry(left, textvariable=self.address_var, width=42)
        self.address_entry.pack(fill=tk.X, pady=(4, 12))
        self.address_entry.bind("<Return>", lambda _e: self.connect_clicked())

        ttk.Label(left, text="รหัส PIN 6 หลักจากหน้าจอแอป Server:").pack(anchor=tk.W)
        self.pin_var = tk.StringVar()
        self.pin_entry = ttk.Entry(left, textvariable=self.pin_var, width=25)
        self.pin_entry.pack(fill=tk.X, pady=(4, 14))
        self.pin_entry.bind("<Return>", lambda _e: self.connect_clicked())

        btn_row = ttk.Frame(left)
        btn_row.pack(fill=tk.X, pady=(0, 12))
        self.connect_btn = ttk.Button(
            btn_row, text="เชื่อมต่อคลาวด์", style="Accent.TButton", command=self.connect_clicked
        )
        self.connect_btn.pack(side=tk.LEFT, fill=tk.X, expand=True, padx=(0, 6))
        ttk.Button(btn_row, text="วางโค้ดจากคลิปบอร์ด", command=self.paste_code_clicked).pack(side=tk.LEFT)

        self.connect_error_var = tk.StringVar()
        ttk.Label(
            left, textvariable=self.connect_error_var, foreground="#DC2626", wraplength=420
        ).pack(anchor=tk.W, pady=(4, 10))

        # Saved History
        ttk.Label(left, text="คลาวด์ที่เคยเชื่อมต่อล่าสุด (ดับเบิลคลิกเพื่อเชื่อมทันที):", style="Sub.TLabel").pack(
            anchor=tk.W, pady=(8, 4)
        )
        self.saved_listbox = tk.Listbox(left, height=7, activestyle="dotbox")
        self.saved_listbox.pack(fill=tk.BOTH, expand=True)
        self.saved_listbox.bind("<Double-Button-1>", self._on_saved_double_click)

        # Right column: Auto-Discovery
        right = ttk.LabelFrame(self.connect_frame, text="เครื่อง Server ที่ตรวจพบอัตโนมัติ (Wi-Fi / Cloud)", padding=16)
        right.pack(side=tk.RIGHT, fill=tk.BOTH, expand=True, padx=(8, 0))

        disc_top = ttk.Frame(right)
        disc_top.pack(fill=tk.X, pady=(0, 8))
        self.scan_btn = ttk.Button(disc_top, text="สแกนหาใหม่", command=self.start_discovery)
        self.scan_btn.pack(side=tk.LEFT)
        self.scan_info_var = tk.StringVar(value="กำลังสแกนหาเครื่อง Server...")
        ttk.Label(disc_top, textvariable=self.scan_info_var, style="Sub.TLabel").pack(side=tk.LEFT, padx=10)

        self.disc_tree = ttk.Treeview(
            right, columns=("address", "source"), show="tree headings", height=14
        )
        self.disc_tree.heading("#0", text="ชื่อเครื่อง")
        self.disc_tree.heading("address", text="ที่อยู่ / Cloud ID")
        self.disc_tree.heading("source", text="ช่องทาง")
        self.disc_tree.column("#0", width=150)
        self.disc_tree.column("address", width=180)
        self.disc_tree.column("source", width=120)
        self.disc_tree.pack(fill=tk.BOTH, expand=True)
        self.disc_tree.bind("<<TreeviewSelect>>", self._on_discovered_select)
        self.disc_tree.bind("<Double-Button-1>", self._on_discovered_double_click)

        ttk.Label(
            right,
            text="คำแนะนำ: คลิกเครื่องที่พบ แล้วใส่รหัส PIN จากหน้าจอแอป PocketCloud Server",
            style="Sub.TLabel",
            wraplength=420,
        ).pack(anchor=tk.W, pady=(8, 0))

    def _build_browser_view(self) -> None:
        self.browser_frame = ttk.Frame(self.main_container)

        # Virtual Drive Strip (Windows File Explorer Mount + 4 GB Limit)
        drive_bar = ttk.LabelFrame(
            self.browser_frame,
            text="ไดรฟ์จำลองใน File Explorer (Built-in WebDAV สูงสุด 4 GB)",
            padding=(10, 6),
        )
        drive_bar.pack(fill=tk.X, pady=(0, 8))

        ttk.Label(drive_bar, text="ไดรฟ์:").pack(side=tk.LEFT, padx=(0, 4))
        self.drive_combo = ttk.Combobox(
            drive_bar,
            textvariable=self.drive_letter_var,
            values=list_available_drive_letters(),
            width=4,
            state="readonly",
        )
        self.drive_combo.pack(side=tk.LEFT, padx=(0, 6))

        self.mount_toggle_btn = ttk.Button(
            drive_bar,
            text="เมาท์เป็นไดรฟ์",
            command=self._toggle_drive_mount,
        )
        self.mount_toggle_btn.pack(side=tk.LEFT, padx=(0, 6))

        self.open_drive_btn = ttk.Button(
            drive_bar,
            text="📂 เปิดใน File Explorer",
            style="Accent.TButton",
            command=self._open_mounted_drive,
            state=tk.DISABLED,
        )
        self.open_drive_btn.pack(side=tk.LEFT, padx=(0, 10))

        self.drive_status_var = tk.StringVar(value="ยังไม่ได้เมาท์ไดรฟ์")
        ttk.Label(drive_bar, textvariable=self.drive_status_var, style="Sub.TLabel").pack(side=tk.LEFT, padx=(0, 8))

        self.limit_4gb_btn = ttk.Button(
            drive_bar,
            text="⚡ ปลดล็อกเพดาน 4 GB",
            command=self._unlock_4gb_limit_clicked,
        )
        self.limit_4gb_btn.pack(side=tk.RIGHT)
        self._refresh_4gb_limit_button()

        # Toolbar
        toolbar = ttk.Frame(self.browser_frame)
        toolbar.pack(fill=tk.X, pady=(0, 8))

        self.back_btn = ttk.Button(toolbar, text="← ย้อนกลับ", command=self.navigate_up)
        self.back_btn.pack(side=tk.LEFT, padx=(0, 4))
        ttk.Button(toolbar, text="↻ รีเฟรช", command=self.refresh_directory).pack(side=tk.LEFT, padx=(0, 8))

        self.download_btn = ttk.Button(toolbar, text="⬇ ดาวน์โหลด", command=self.download_selected)
        self.download_btn.pack(side=tk.LEFT, padx=(0, 4))
        self.open_btn = ttk.Button(toolbar, text="↗ เปิดไฟล์", command=self.open_selected_external)
        self.open_btn.pack(side=tk.LEFT, padx=(0, 8))

        self.upload_btn = ttk.Button(toolbar, text="⬆ อัปโหลดไฟล์", style="Accent.TButton", command=self.upload_files)
        self.upload_btn.pack(side=tk.LEFT, padx=(0, 4))
        self.mkdir_btn = ttk.Button(toolbar, text="+ โฟลเดอร์ใหม่", command=self.create_folder_clicked)
        self.mkdir_btn.pack(side=tk.LEFT, padx=(0, 4))
        self.delete_btn = ttk.Button(toolbar, text="ลบ", command=self.delete_selected)
        self.delete_btn.pack(side=tk.LEFT, padx=(0, 12))

        ttk.Label(toolbar, text="ค้นหา:").pack(side=tk.LEFT)
        self.search_var = tk.StringVar()
        self.search_var.trace_add("write", lambda *_: self._render_items())
        ttk.Entry(toolbar, textvariable=self.search_var, width=22).pack(side=tk.LEFT, padx=(4, 0))

        # Path Breadcrumb
        self.path_var = tk.StringVar(value="/")
        path_bar = ttk.Frame(self.browser_frame)
        path_bar.pack(fill=tk.X, pady=(0, 6))
        ttk.Label(path_bar, text="ตำแหน่ง:", style="Sub.TLabel").pack(side=tk.LEFT)
        ttk.Label(path_bar, textvariable=self.path_var, font=("Segoe UI", 10, "bold")).pack(side=tk.LEFT, padx=6)

        # Split pane: File Table + Quick Preview Panel
        paned = ttk.Panedwindow(self.browser_frame, orient=tk.HORIZONTAL)
        paned.pack(fill=tk.BOTH, expand=True)

        list_panel = ttk.Frame(paned)
        paned.add(list_panel, weight=3)

        self.file_tree = ttk.Treeview(
            list_panel,
            columns=("type", "size", "modified"),
            show="tree headings",
            selectmode="extended",
        )
        self.file_tree.heading("#0", text="ชื่อไฟล์ / โฟลเดอร์")
        self.file_tree.heading("type", text="ประเภท")
        self.file_tree.heading("size", text="ขนาด")
        self.file_tree.heading("modified", text="แก้ไขล่าสุด")
        self.file_tree.column("#0", width=330)
        self.file_tree.column("type", width=110)
        self.file_tree.column("size", width=95, anchor=tk.E)
        self.file_tree.column("modified", width=140, anchor=tk.CENTER)

        yscroll = ttk.Scrollbar(list_panel, orient=tk.VERTICAL, command=self.file_tree.yview)
        self.file_tree.configure(yscrollcommand=yscroll.set)
        self.file_tree.pack(side=tk.LEFT, fill=tk.BOTH, expand=True)
        yscroll.pack(side=tk.RIGHT, fill=tk.Y)

        self.file_tree.bind("<<TreeviewSelect>>", self._on_file_select)
        self.file_tree.bind("<Double-Button-1>", self._on_file_double_click)

        # Preview Pane
        preview_panel = ttk.LabelFrame(paned, text="พรีวิวไฟล์", padding=10)
        paned.add(preview_panel, weight=1)

        self.preview_title_var = tk.StringVar(value="เลือกไฟล์เพื่อดูตัวอย่าง")
        ttk.Label(preview_panel, textvariable=self.preview_title_var, wraplength=260, font=("Segoe UI", 10, "bold")).pack(
            anchor=tk.W, pady=(0, 6)
        )
        self.preview_img_label = ttk.Label(preview_panel, anchor=tk.CENTER)
        self.preview_img_label.pack(fill=tk.BOTH, expand=True)
        self.preview_text = tk.Text(preview_panel, wrap=tk.WORD, width=32, height=16, state=tk.DISABLED)

    def _show_connect_view(self) -> None:
        self.browser_frame.pack_forget()
        self.connect_frame.pack(fill=tk.BOTH, expand=True)
        self.disconnect_btn.configure(state=tk.DISABLED)
        self.conn_badge.configure(text="ยังไม่เชื่อมต่อ")

    def _show_browser_view(self) -> None:
        self.connect_frame.pack_forget()
        self.browser_frame.pack(fill=tk.BOTH, expand=True)
        self.disconnect_btn.configure(state=tk.NORMAL)
        if self.server_info:
            self.conn_badge.configure(
                text=f"เชื่อมต่อแล้ว: {self.server_info.device_name} ({self.connection_mode})"
            )
            write_state = tk.NORMAL if self.server_info.allow_write else tk.DISABLED
            self.upload_btn.configure(state=write_state)
            self.mkdir_btn.configure(state=write_state)
            self.delete_btn.configure(state=write_state)

    # ------------------------------------------------------------------
    # Discovery & Connection
    # ------------------------------------------------------------------

    def start_discovery(self) -> None:
        self._scan_stop.set()
        self._scan_stop = threading.Event()
        stop_ev = self._scan_stop
        self.discovered.clear()
        for iid in self.disc_tree.get_children():
            self.disc_tree.delete(iid)
        self.scan_info_var.set("กำลังสแกนหาเครื่อง Server (UDP + LAN + Cloud)...")
        self.scan_btn.configure(state=tk.DISABLED)

        def _on_found(server: DiscoveredServer) -> None:
            self.root.after(0, lambda s=server: self._add_discovered_row(s))

        def _worker() -> None:
            try:
                discover_servers(_on_found, stop_event=stop_ev)
            finally:
                self.root.after(0, self._on_discovery_done)

        threading.Thread(target=_worker, daemon=True).start()

    def _add_discovered_row(self, server: DiscoveredServer) -> None:
        for idx, existing in enumerate(self.discovered):
            if existing.address.lower() == server.address.lower() or (
                server.cloud_id and existing.cloud_id.upper() == server.cloud_id.upper()
            ):
                self.discovered[idx] = server
                self._rerender_discovered()
                return
        self.discovered.append(server)
        self._rerender_discovered()

    def _rerender_discovered(self) -> None:
        for iid in self.disc_tree.get_children():
            self.disc_tree.delete(iid)
        for idx, s in enumerate(self.discovered):
            self.disc_tree.insert("", tk.END, iid=str(idx), text=s.service_name, values=(s.address, s.source))
        self.scan_info_var.set(f"พบเครื่อง Server {len(self.discovered)} เครื่อง")

    def _on_discovery_done(self) -> None:
        self.scan_btn.configure(state=tk.NORMAL)
        if not self.discovered:
            self.scan_info_var.set("ยังไม่พบอัตโนมัติ — กรอกรหัส Cloud ID 6 หลักหรือ URL ด้านซ้ายได้เลย")
        else:
            self.scan_info_var.set(f"สแกนเสร็จแล้ว พบ {len(self.discovered)} เครื่อง")

    def _on_discovered_select(self, _event) -> None:
        sel = self.disc_tree.selection()
        if not sel:
            return
        idx = int(sel[0])
        if 0 <= idx < len(self.discovered):
            srv = self.discovered[idx]
            self.address_var.set(srv.address)
            self._selected_cert_fp = srv.tls_cert_sha256

    def _on_discovered_double_click(self, _event) -> None:
        self._on_discovered_select(None)
        if self.pin_var.get().strip():
            self.connect_clicked(tls_cert_sha256=getattr(self, "_selected_cert_fp", ""))
        else:
            self.pin_entry.focus_set()

    def _refresh_saved_list(self) -> None:
        self.saved_listbox.delete(0, tk.END)
        for s in self.saved_servers:
            label = f"{s.get('deviceName', 'PocketCloud')} ({s.get('rootFolderName', '')}) — {s.get('address', '')}"
            self.saved_listbox.insert(tk.END, label)

    def _on_saved_double_click(self, _event) -> None:
        sel = self.saved_listbox.curselection()
        if not sel:
            return
        entry = self.saved_servers[sel[0]]
        self.address_var.set(entry.get("address", ""))
        self.pin_var.set(entry.get("pin", ""))
        self.connect_clicked(tls_cert_sha256=entry.get("tlsCertSha256", ""))

    def paste_code_clicked(self) -> None:
        try:
            text = self.root.clipboard_get().strip()
        except Exception:
            text = ""
        if not text:
            messagebox.showinfo("คลิปบอร์ดว่าง", "ไม่พบข้อความในคลิปบอร์ด")
            return
        parsed = parse_connection_link(text)
        if parsed:
            if parsed.cloud_id:
                self.address_var.set(format_cloud_code_display(parsed.cloud_id))
            elif parsed.url:
                self.address_var.set(parsed.url)
            if parsed.pin:
                self.pin_var.set(parsed.pin)
            self.connect_error_var.set("")
            self.connect_clicked(raw_override=text, tls_cert_sha256=parsed.tls_cert_sha256)
        else:
            self.address_var.set(text)
            self.connect_error_var.set("")

    def connect_clicked(self, raw_override: Optional[str] = None, tls_cert_sha256: str = "") -> None:
        raw_input = (raw_override or self.address_var.get()).strip()
        raw_pin = self.pin_var.get().strip()
        if not raw_input:
            self.connect_error_var.set("กรุณากรอกรหัส Cloud ID หรือ Server URL")
            return

        initial_fp = tls_cert_sha256 or getattr(self, "_selected_cert_fp", "")
        self.connect_error_var.set("")
        self.connect_btn.configure(state=tk.DISABLED)
        self.status_var.set("กำลังเชื่อมต่อเครื่อง PocketCloud Server...")
        self.progress.configure(mode="indeterminate")
        self.progress.start(12)

        def _worker() -> None:
            bridge: Optional[LocalLoopbackHttpBridge] = None
            try:
                parsed = parse_connection_link(raw_input)
                cloud_id = ""
                direct_url = ""
                pin = raw_pin
                display_addr = raw_input
                cert_fp = initial_fp

                if parsed:
                    pin = parsed.pin or raw_pin
                    cloud_id = normalize_cloud_code(parsed.cloud_id)
                    direct_url = parsed.url if not parsed.url.lower().startswith("cloud://") else ""
                    display_addr = format_cloud_code_display(cloud_id) if cloud_id else parsed.url
                    cert_fp = parsed.tls_cert_sha256 or cert_fp
                elif is_likely_cloud_code(raw_input):
                    cloud_id = normalize_cloud_code(raw_input)
                    display_addr = format_cloud_code_display(cloud_id)
                else:
                    direct_url = normalize_base_url(raw_input)
                    display_addr = direct_url

                if not cert_fp:
                    for entry in self.saved_servers:
                        if entry.get("address", "").lower() == display_addr.lower() or (
                            cloud_id and normalize_cloud_code(entry.get("cloudId", "")) == cloud_id
                        ):
                            cert_fp = entry.get("tlsCertSha256", "")
                            break

                if cloud_id:
                    resolved = connect_via_cloud_code(
                        cloud_code=cloud_id,
                        pin=pin,
                        hint_urls=[direct_url] if direct_url else [],
                        pinned_tls_cert_sha256=cert_fp,
                    )
                    bridge = resolved.bridge
                    effective_fp = resolved.tls_cert_sha256 or cert_fp
                    client = CloudApiClient(
                        resolved.http_base_url,
                        pin,
                        expected_tls_cert_sha256=effective_fp,
                    )
                    info = client.get_server_info()
                    mode = resolved.mode
                    cert_fp = info.tls_cert_sha256 or effective_fp
                else:
                    client = CloudApiClient(
                        direct_url,
                        pin,
                        expected_tls_cert_sha256=cert_fp,
                    )
                    info = client.get_server_info()
                    cert_fp = info.tls_cert_sha256 or cert_fp
                    mode = (
                        "Direct HTTPS (TLS Pinned)"
                        if client.base_url.startswith("https://") and cert_fp
                        else ("Direct HTTPS (TLS)" if client.base_url.startswith("https://") else "Direct Wi-Fi/LAN")
                    )

                saved = _save_server_entry(
                    {
                        "address": display_addr,
                        "pin": pin,
                        "deviceName": info.device_name,
                        "rootFolderName": info.root_folder_name,
                        "cloudId": cloud_id,
                        "tlsCertSha256": cert_fp,
                    }
                )
                self.root.after(
                    0, lambda: self._on_connected(client, bridge, info, mode, saved, display_addr, pin)
                )
            except CloudAuthError as exc:
                if bridge:
                    bridge.close()
                self.root.after(0, lambda m=str(exc): self._on_connect_failed(m))
            except Exception as exc:
                if bridge:
                    bridge.close()
                self.root.after(0, lambda m=str(exc): self._on_connect_failed(m))

        threading.Thread(target=_worker, daemon=True).start()

    def _on_connected(
        self,
        client: CloudApiClient,
        bridge: Optional[LocalLoopbackHttpBridge],
        info: ServerInfo,
        mode: str,
        saved: List[dict],
        display_addr: str,
        pin: str,
    ) -> None:
        self._stop_progress()
        self._scan_stop.set()
        self.connect_btn.configure(state=tk.NORMAL)
        self.api_client = client
        self.tunnel_bridge = bridge
        self.server_info = info
        self.connection_mode = mode
        self.saved_servers = saved
        self.address_var.set(display_addr)
        self.pin_var.set(pin)
        self._refresh_saved_list()
        self._show_browser_view()
        self._start_shutdown_monitor(client, bridge)
        self._refresh_drive_letters()
        self._refresh_4gb_limit_button()
        if self.auto_mount_drive_var.get():
            self._mount_drive_async(auto_open_explorer=False)
        self.load_directory("")

    def _refresh_drive_letters(self) -> None:
        avail = list_available_drive_letters()
        cur = self.drive_letter_var.get()
        if self.drive_mounter.is_mounted and self.drive_mounter.mounted_drive:
            if self.drive_mounter.mounted_drive not in avail:
                avail.insert(0, self.drive_mounter.mounted_drive)
            self.drive_letter_var.set(self.drive_mounter.mounted_drive)
        elif cur not in avail and avail:
            self.drive_letter_var.set(avail[0])
        self.drive_combo.configure(values=avail)

    def _refresh_4gb_limit_button(self) -> None:
        if platform.system() != "Windows":
            self.limit_4gb_btn.configure(text="WebDAV 4 GB", state=tk.DISABLED)
            return
        if is_windows_4gb_limit_enabled():
            self.limit_4gb_btn.configure(text="✓ เพดาน 4 GB พร้อมใช้", state=tk.DISABLED)
        else:
            cur_limit = get_windows_webdav_limit_bytes()
            cur_label = format_file_size(cur_limit) if cur_limit else "50 MB"
            self.limit_4gb_btn.configure(text=f"⚡ ปลดล็อก 4 GB (ตอนนี้ {cur_label})", state=tk.NORMAL)

    def _toggle_drive_mount(self) -> None:
        if self.drive_mounter.is_mounted:
            self._unmount_drive_async()
        else:
            self._mount_drive_async(auto_open_explorer=True)

    def _mount_drive_async(self, auto_open_explorer: bool = False) -> None:
        client = self.api_client
        info = self.server_info
        if not client or not info:
            return
        letter = self.drive_letter_var.get().strip() or "P:"
        self.mount_toggle_btn.configure(state=tk.DISABLED, text="กำลังเมาท์...")
        self.open_drive_btn.configure(state=tk.DISABLED)
        self.drive_combo.configure(state=tk.DISABLED)
        self.drive_status_var.set(f"กำลังเมาท์ไดรฟ์ {letter}\\ ...")

        def _worker() -> None:
            ok, msg = self.drive_mounter.mount(
                api_client=client,
                drive_letter=letter,
                device_name=info.device_name,
                allow_write=info.allow_write,
                on_activity=lambda m: self.root.after(0, lambda text=m: self.status_var.set(text)),
            )

            def _finish() -> None:
                if self.api_client is not client:
                    if ok:
                        threading.Thread(target=self.drive_mounter.unmount, daemon=True).start()
                    return
                self.mount_toggle_btn.configure(state=tk.NORMAL)
                if ok:
                    mounted = self.drive_mounter.mounted_drive
                    self.mount_toggle_btn.configure(text=f"ถอดไดรฟ์ {mounted}")
                    self.open_drive_btn.configure(state=tk.NORMAL, text=f"📂 เปิดไดรฟ์ {mounted}\\")
                    self.drive_status_var.set(f"พร้อมใช้งานที่ {mounted}\\ (เปิดใน File Explorer ได้เลย)")
                    self.status_var.set(msg)
                    if auto_open_explorer:
                        self.drive_mounter.open_in_explorer()
                    self._maybe_offer_4gb_upgrade()
                else:
                    self.mount_toggle_btn.configure(text="เมาท์เป็นไดรฟ์")
                    self.open_drive_btn.configure(state=tk.DISABLED, text="📂 เปิดใน File Explorer")
                    self.drive_combo.configure(state="readonly")
                    self.drive_status_var.set(msg)
                    self.status_var.set(msg)

            self.root.after(0, _finish)

        threading.Thread(target=_worker, daemon=True).start()

    def _maybe_offer_4gb_upgrade(self) -> None:
        if platform.system() != "Windows" or self._prompted_4gb_once or is_windows_4gb_limit_enabled():
            return
        self._prompted_4gb_once = True
        cur_limit = get_windows_webdav_limit_bytes()
        cur_label = format_file_size(cur_limit) if cur_limit else "50 MB"
        ask = messagebox.askyesno(
            "ขยายเพดานขนาดไฟล์ไดรฟ์เป็น 4 GB",
            f"Windows จำกัดขนาดไฟล์ผ่านไดรฟ์ WebDAV ไว้เริ่มต้นที่ {cur_label}/ไฟล์\n\n"
            "ต้องการปลดล็อกเพดานเป็น 4 GB (+ ขยาย Timeout และรีสตาร์ท WebClient อัตโนมัติ) เลยไหมครับ?\n"
            "(ทำเพียงครั้งเดียว และจะขอสิทธิ์ผู้ดูแลระบบ UAC 1 ครั้ง)",
            parent=self.root,
        )
        if ask:
            self._unlock_4gb_limit_clicked()

    def _unlock_4gb_limit_clicked(self) -> None:
        if platform.system() != "Windows":
            return
        was_mounted = self.drive_mounter.is_mounted
        self.limit_4gb_btn.configure(state=tk.DISABLED, text="กำลังตั้งค่า 4 GB...")
        self.status_var.set("กำลังตั้งค่าเพดานไฟล์ WebDAV เป็น 4 GB (กรุณากดอนุญาต UAC)...")

        def _worker() -> None:
            if was_mounted:
                self.drive_mounter.unmount()
            ok, msg = apply_windows_4gb_limit()

            def _done() -> None:
                self._refresh_4gb_limit_button()
                self.status_var.set(msg)
                if ok:
                    messagebox.showinfo("ตั้งค่าเพดาน 4 GB สำเร็จ", msg, parent=self.root)
                    if was_mounted and self.api_client is not None:
                        self._mount_drive_async(auto_open_explorer=False)
                else:
                    messagebox.showwarning("ตั้งค่าเพดาน 4 GB ไม่สำเร็จ", msg, parent=self.root)
                    if was_mounted and self.api_client is not None:
                        self._mount_drive_async(auto_open_explorer=False)

            self.root.after(0, _done)

        threading.Thread(target=_worker, daemon=True).start()

    def _unmount_drive_async(self) -> None:
        self.mount_toggle_btn.configure(state=tk.DISABLED, text="กำลังถอดไดรฟ์...")
        self.open_drive_btn.configure(state=tk.DISABLED)

        def _worker() -> None:
            self.drive_mounter.unmount()

            def _done() -> None:
                self.mount_toggle_btn.configure(state=tk.NORMAL, text="เมาท์เป็นไดรฟ์")
                self.open_drive_btn.configure(state=tk.DISABLED, text="📂 เปิดใน File Explorer")
                self.drive_combo.configure(state="readonly")
                self._refresh_drive_letters()
                self.drive_status_var.set("ถอดไดรฟ์แล้ว")
                self.status_var.set("ถอดไดรฟ์จำลองออกจาก File Explorer แล้ว")

            self.root.after(0, _done)

        threading.Thread(target=_worker, daemon=True).start()

    def _open_mounted_drive(self) -> None:
        if not self.drive_mounter.open_in_explorer():
            messagebox.showinfo("ยังไม่ได้เมาท์ไดรฟ์", "กรุณากดปุ่ม เมาท์เป็นไดรฟ์ ก่อนครับ", parent=self.root)

    def _start_shutdown_monitor(
        self,
        client: CloudApiClient,
        bridge: Optional[LocalLoopbackHttpBridge],
    ) -> None:
        if getattr(self, "_event_stop", None) is not None:
            self._event_stop.set()
        stop_ev = threading.Event()
        self._event_stop = stop_ev

        # Connection health watchdog (works for BOTH Direct HTTPS/LAN and Cloud ID E2EE):
        # If the server crashes, Wi-Fi drops, or the tunnel dies without a graceful shutdown signal,
        # auto-disconnect and force-unmount the virtual drive so no ghost drive stays stuck.
        def _health_watchdog() -> None:
            consecutive_failures = 0
            while not stop_ev.wait(8.0):
                if self.api_client is not client:
                    return
                if client.ping(timeout=5.0):
                    consecutive_failures = 0
                else:
                    consecutive_failures += 1
                    if consecutive_failures >= 3 and not stop_ev.is_set() and self.api_client is client:
                        self.root.after(
                            0,
                            lambda: self._handle_remote_server_shutdown(
                                "ขาดการเชื่อมต่อกับเซิร์ฟเวอร์ ระบบตัดการเชื่อมต่อและถอดไดรฟ์จำลองอัตโนมัติ"
                            ),
                        )
                        return

        threading.Thread(target=_health_watchdog, daemon=True).start()

        if bridge is not None:
            bridge.set_on_server_shutdown(
                lambda reason: self.root.after(0, lambda r=reason: self._handle_remote_server_shutdown(r))
            )
            return

        def _sse_worker() -> None:
            while not stop_ev.is_set() and self.api_client is client:
                try:
                    got_shutdown = client.listen_server_events(
                        stop_ev,
                        lambda reason: self.root.after(0, lambda r=reason: self._handle_remote_server_shutdown(r)),
                    )
                    if got_shutdown or stop_ev.is_set():
                        return
                    return
                except Exception:
                    if stop_ev.wait(4.0):
                        return

        threading.Thread(target=_sse_worker, daemon=True).start()

    def _handle_remote_server_shutdown(self, reason: str) -> None:
        if self.api_client is None and self.tunnel_bridge is None:
            return
        dev_name = self.server_info.device_name if self.server_info else ""
        if reason and "ขาดการเชื่อมต่อ" in reason:
            notice = reason
        else:
            notice = (
                f"เซิร์ฟเวอร์ {dev_name} ปิดการทำงานแล้ว ระบบตัดการเชื่อมต่ออัตโนมัติ"
                if dev_name
                else (reason or "เซิร์ฟเวอร์ปิดการทำงานแล้ว ระบบตัดการเชื่อมต่ออัตโนมัติ")
            )
        self.disconnect(remote_notice=notice)

    def _on_connect_failed(self, msg: str) -> None:
        self._stop_progress()
        self.connect_btn.configure(state=tk.NORMAL)
        self.connect_error_var.set(msg)
        self.status_var.set("เชื่อมต่อไม่สำเร็จ")

    @staticmethod
    def _clear_local_temp_cache() -> None:
        cache_dir = os.path.join(tempfile.gettempdir(), "pocketcloud_cache")
        if os.path.isdir(cache_dir):
            try:
                shutil.rmtree(cache_dir, ignore_errors=True)
            except Exception:
                pass

    def disconnect(self, remote_notice: Optional[str] = None) -> None:
        ev = getattr(self, "_event_stop", None)
        if ev is not None:
            ev.set()
        old_client = self.api_client
        old_bridge = self.tunnel_bridge
        self.api_client = None
        self.tunnel_bridge = None

        def _cleanup_bg() -> None:
            try:
                self.drive_mounter.unmount()
            except Exception:
                pass
            if old_client is not None:
                try:
                    old_client.close()
                except Exception:
                    pass
            if old_bridge is not None:
                try:
                    old_bridge.close()
                except Exception:
                    pass
            if self.auto_clear_cache_var.get():
                self._clear_local_temp_cache()

        cleanup_t = threading.Thread(target=_cleanup_bg, daemon=False)
        self._active_cleanup_thread = cleanup_t
        cleanup_t.start()
        self.mount_toggle_btn.configure(state=tk.NORMAL, text="เมาท์เป็นไดรฟ์")
        self.open_drive_btn.configure(state=tk.DISABLED, text="📂 เปิดใน File Explorer")
        self.drive_combo.configure(state="readonly")
        self.drive_status_var.set("ยังไม่ได้เมาท์ไดรฟ์")
        self.server_info = None
        self.all_items.clear()
        self.current_path = ""
        self._clear_preview()
        self._show_connect_view()
        self.connect_error_var.set(remote_notice or "")
        if remote_notice:
            self.status_var.set(remote_notice)
        elif self.auto_clear_cache_var.get():
            self.status_var.set("ตัดการเชื่อมต่อ ถอดไดรฟ์ และล้างแคชชั่วคราวแล้ว")
        else:
            self.status_var.set("ตัดการเชื่อมต่อและถอดไดรฟ์แล้ว")

    # ------------------------------------------------------------------
    # File Browser Actions
    # ------------------------------------------------------------------

    def load_directory(self, path: str) -> None:
        client = self.api_client
        if not client:
            return
        self.status_var.set(f"กำลังโหลดโฟลเดอร์ /{path} ...")
        self._clear_preview()

        def _worker() -> None:
            try:
                items = client.list_files(path)
                self.root.after(0, lambda: self._on_directory_loaded(path, items))
            except Exception as exc:
                self.root.after(0, lambda m=str(exc): self._show_error("โหลดโฟลเดอร์ไม่สำเร็จ", m))

        threading.Thread(target=_worker, daemon=True).start()

    def _on_directory_loaded(self, path: str, items: List[CloudItem]) -> None:
        self.current_path = path
        self.all_items = items
        self.search_var.set("")
        root_name = self.server_info.root_folder_name if self.server_info else "หน้าหลัก"
        self.path_var.set(f"{root_name} / {path}" if path else root_name)
        self.back_btn.configure(state=tk.NORMAL if path else tk.DISABLED)
        self._render_items()
        self.status_var.set(f"พบทั้งหมด {len(items)} รายการ")

    def _render_items(self) -> None:
        for iid in self.file_tree.get_children():
            self.file_tree.delete(iid)
        self.item_by_iid.clear()
        q = self.search_var.get().strip().lower()
        filtered = [it for it in self.all_items if not q or q in it.name.lower()]
        for idx, item in enumerate(filtered):
            iid = str(idx)
            self.item_by_iid[iid] = item
            icon_prefix = "📁 " if item.is_directory else "📄 "
            kind = "โฟลเดอร์" if item.is_directory else (item.mime_type.split("/")[-1][:14] or "ไฟล์")
            size_str = "-" if item.is_directory else format_file_size(item.size)
            mod_str = (
                datetime.datetime.fromtimestamp(item.last_modified / 1000.0).strftime("%d/%m/%Y %H:%M")
                if item.last_modified > 0
                else "-"
            )
            self.file_tree.insert("", tk.END, iid=iid, text=icon_prefix + item.name, values=(kind, size_str, mod_str))

    def refresh_directory(self) -> None:
        self.load_directory(self.current_path)

    def navigate_up(self) -> None:
        if not self.current_path:
            return
        parent = self.current_path.rsplit("/", 1)[0] if "/" in self.current_path else ""
        self.load_directory(parent)

    def _selected_items(self) -> List[CloudItem]:
        return [self.item_by_iid[iid] for iid in self.file_tree.selection() if iid in self.item_by_iid]

    def _on_file_select(self, _event) -> None:
        items = self._selected_items()
        if len(items) != 1 or items[0].is_directory:
            self._clear_preview()
            return
        item = items[0]
        if _is_image_item(item):
            self._load_image_preview(item)
        elif _is_text_item(item):
            self._load_text_preview(item)
        else:
            self._clear_preview(f"{item.name}\n({format_file_size(item.size)})\nกด \"เปิดไฟล์\" หรือ \"ดาวน์โหลด\"")

    def _on_file_double_click(self, _event) -> None:
        items = self._selected_items()
        if not items:
            return
        item = items[0]
        if item.is_directory:
            self.load_directory(item.path)
        else:
            self.open_selected_external()

    def _clear_preview(self, title: str = "เลือกไฟล์เพื่อดูตัวอย่าง") -> None:
        self.preview_title_var.set(title)
        self._preview_photo = None
        self.preview_img_label.configure(image="")
        self.preview_text.pack_forget()
        self.preview_img_label.pack(fill=tk.BOTH, expand=True)

    def _load_image_preview(self, item: CloudItem) -> None:
        client = self.api_client
        if not client:
            return
        self.preview_title_var.set(f"กำลังโหลดรูปตัวอย่าง: {item.name}...")
        self.preview_text.pack_forget()
        self.preview_img_label.pack(fill=tk.BOTH, expand=True)
        self.preview_img_label.configure(image="")

        def _worker() -> None:
            raw = client.fetch_thumbnail(item.path, size=600)
            if not raw:
                self.root.after(0, lambda: self.preview_title_var.set(f"{item.name}\n(ไม่มีรูปตัวอย่าง)"))
                return
            try:
                img = Image.open(io.BytesIO(raw))
                img.thumbnail((280, 380))
                self.root.after(0, lambda im=img: self._show_preview_image(item, im))
            except Exception:
                self.root.after(0, lambda: self.preview_title_var.set(f"{item.name}\n(แสดงตัวอย่างไม่ได้)"))

        threading.Thread(target=_worker, daemon=True).start()

    def _show_preview_image(self, item: CloudItem, pil_img: Image.Image) -> None:
        photo = ImageTk.PhotoImage(pil_img)
        self._preview_photo = photo
        self.preview_title_var.set(f"{item.name} ({format_file_size(item.size)})")
        self.preview_img_label.configure(image=photo)

    def _load_text_preview(self, item: CloudItem) -> None:
        client = self.api_client
        if not client:
            return
        self.preview_title_var.set(f"กำลังอ่าน {item.name}...")

        def _worker() -> None:
            try:
                txt = client.fetch_text_preview(item.path, max_bytes=64 * 1024)
                self.root.after(0, lambda t=txt: self._show_preview_text(item, t))
            except Exception as exc:
                self.root.after(0, lambda m=str(exc): self.preview_title_var.set(f"อ่านไม่ได้: {m}"))

        threading.Thread(target=_worker, daemon=True).start()

    def _show_preview_text(self, item: CloudItem, text: str) -> None:
        self.preview_title_var.set(f"{item.name} ({format_file_size(item.size)})")
        self.preview_img_label.pack_forget()
        self.preview_text.pack(fill=tk.BOTH, expand=True)
        self.preview_text.configure(state=tk.NORMAL)
        self.preview_text.delete("1.0", tk.END)
        self.preview_text.insert("1.0", text)
        self.preview_text.configure(state=tk.DISABLED)

    def download_selected(self) -> None:
        client = self.api_client
        files = [it for it in self._selected_items() if not it.is_directory]
        if not client or not files:
            messagebox.showinfo("เลือกไฟล์", "กรุณาเลือกไฟล์ที่ต้องการดาวน์โหลด")
            return

        if len(files) == 1:
            target = files[0]
            dest = filedialog.asksaveasfilename(title="บันทึกไฟล์เป็น", initialfile=target.name)
            if not dest:
                return
            tasks = [(target, dest)]
        else:
            dest_dir = filedialog.askdirectory(title="เลือกโฟลเดอร์ปลายทางสำหรับบันทึกไฟล์")
            if not dest_dir:
                return
            tasks = [(it, os.path.join(dest_dir, it.name)) for it in files]

        def _worker() -> None:
            try:
                for item, dest_path in tasks:
                    self.root.after(0, lambda n=item.name: self.status_var.set(f"กำลังดาวน์โหลด {n}..."))
                    client.download_file(
                        item.path,
                        dest_path,
                        on_progress=lambda d, t, n=item.name: self.root.after(
                            0, lambda: self._update_progress(f"กำลังดาวน์โหลด {n}", d, t)
                        ),
                    )
                self.root.after(
                    0,
                    lambda: (
                        self._stop_progress(),
                        self.status_var.set(f"ดาวน์โหลดเสร็จสิ้น {len(tasks)} ไฟล์"),
                        messagebox.showinfo("ดาวน์โหลดสำเร็จ", f"บันทึกไฟล์เรียบร้อยแล้ว ({len(tasks)} ไฟล์)"),
                    ),
                )
            except Exception as exc:
                self.root.after(0, lambda m=str(exc): self._show_error("ดาวน์โหลดไม่สำเร็จ", m))

        threading.Thread(target=_worker, daemon=True).start()

    def open_selected_external(self) -> None:
        client = self.api_client
        files = [it for it in self._selected_items() if not it.is_directory]
        if not client or not files:
            return
        item = files[0]
        cache_dir = os.path.join(tempfile.gettempdir(), "pocketcloud_cache")
        os.makedirs(cache_dir, exist_ok=True)
        dest = os.path.join(cache_dir, item.name)

        def _worker() -> None:
            try:
                client.download_file(
                    item.path,
                    dest,
                    on_progress=lambda d, t: self.root.after(
                        0, lambda: self._update_progress(f"กำลังเตรียมเปิด {item.name}", d, t)
                    ),
                )
                self.root.after(
                    0,
                    lambda: (
                        self._stop_progress(),
                        self.status_var.set(f"เปิดไฟล์ {item.name}"),
                        _open_with_os_default(dest),
                    ),
                )
            except Exception as exc:
                self.root.after(0, lambda m=str(exc): self._show_error("เปิดไฟล์ไม่สำเร็จ", m))

        threading.Thread(target=_worker, daemon=True).start()

    def upload_files(self) -> None:
        client = self.api_client
        if not client:
            return
        paths = filedialog.askopenfilenames(title="เลือกไฟล์ที่ต้องการอัปโหลดขึ้นคลาวด์มือถือ")
        if not paths:
            return
        target_folder = self.current_path

        def _worker() -> None:
            try:
                for p in paths:
                    fname = os.path.basename(p)
                    client.upload_file(
                        target_folder,
                        p,
                        on_progress=lambda d, t, n=fname: self.root.after(
                            0, lambda: self._update_progress(f"กำลังอัปโหลด {n}", d, t)
                        ),
                    )
                self.root.after(
                    0,
                    lambda: (
                        self._stop_progress(),
                        self.status_var.set(f"อัปโหลดเสร็จสิ้น {len(paths)} ไฟล์"),
                        self.load_directory(target_folder),
                    ),
                )
            except Exception as exc:
                self.root.after(0, lambda m=str(exc): self._show_error("อัปโหลดไม่สำเร็จ", m))

        threading.Thread(target=_worker, daemon=True).start()

    def create_folder_clicked(self) -> None:
        client = self.api_client
        if not client:
            return
        name = simpledialog.askstring("สร้างโฟลเดอร์ใหม่", "กรอกชื่อโฟลเดอร์:", parent=self.root)
        if not name or not name.strip():
            return
        target_folder = self.current_path

        def _worker() -> None:
            try:
                client.create_folder(target_folder, name.strip())
                self.root.after(0, lambda: self.load_directory(target_folder))
            except Exception as exc:
                self.root.after(0, lambda m=str(exc): self._show_error("สร้างโฟลเดอร์ไม่สำเร็จ", m))

        threading.Thread(target=_worker, daemon=True).start()

    def delete_selected(self) -> None:
        client = self.api_client
        items = self._selected_items()
        if not client or not items:
            return
        names = ", ".join(it.name for it in items[:3]) + (" ..." if len(items) > 3 else "")
        if not messagebox.askyesno("ยืนยันการลบ", f"ต้องการลบ {names} ออกจากเครื่อง Server ใช่หรือไม่?"):
            return
        target_folder = self.current_path

        def _worker() -> None:
            try:
                for it in items:
                    client.delete_item(it.path)
                self.root.after(0, lambda: self.load_directory(target_folder))
            except Exception as exc:
                self.root.after(0, lambda m=str(exc): self._show_error("ลบไฟล์ไม่สำเร็จ", m))

        threading.Thread(target=_worker, daemon=True).start()

    def _update_progress(self, label: str, done: int, total: int) -> None:
        self.progress.stop()
        if total > 0:
            self.progress.configure(mode="determinate", maximum=total, value=done)
            pct = int((done / total) * 100)
            self.status_var.set(f"{label}: {format_file_size(done)} / {format_file_size(total)} ({pct}%)")
        else:
            self.progress.configure(mode="indeterminate")
            self.progress.start(15)
            self.status_var.set(f"{label}: {format_file_size(done)}")

    def _stop_progress(self) -> None:
        self.progress.stop()
        self.progress.configure(mode="determinate", value=0)

    def _show_error(self, title: str, msg: str) -> None:
        self._stop_progress()
        self.status_var.set(f"{title}: {msg}")
        messagebox.showerror(title, msg)

    def _on_close(self) -> None:
        self._scan_stop.set()
        ev = getattr(self, "_event_stop", None)
        if ev is not None:
            ev.set()
        try:
            self.drive_mounter.unmount()
        except Exception:
            pass
        cleanup_t = getattr(self, "_active_cleanup_thread", None)
        if cleanup_t is not None and cleanup_t.is_alive():
            try:
                cleanup_t.join(timeout=5.0)
            except Exception:
                pass
        if self.api_client:
            self.api_client.close()
        if self.tunnel_bridge:
            self.tunnel_bridge.close()
        if self.auto_clear_cache_var.get():
            self._clear_local_temp_cache()
        self.root.destroy()


def run_gui() -> None:
    root = tk.Tk()
    PocketCloudDesktopApp(root)
    root.mainloop()
