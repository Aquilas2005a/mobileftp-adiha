"""Onglet Tkinter « À distance » (partager ou recevoir des fichiers par Internet)."""
import asyncio
import json
import queue
import socket
import threading
import tkinter as tk
from pathlib import Path
from tkinter import filedialog, messagebox, ttk

import remote_transfer as rt

try:
    from remote_defaults import SERVER_KEY, SIGNALING_URL
except ImportError:
    SIGNALING_URL = 'wss://mobileftp-signaling.onrender.com/ws'
    SERVER_KEY = ''

FULL_WARNING = ('La personne qui reçoit ton invitation pourra parcourir et COPIER tous les fichiers de ce PC '
                'auxquels ton compte a accès, y compris des documents privés et des mots de passe enregistrés '
                'dans des fichiers. Elle ne pourra ni modifier ni supprimer.\n\n'
                'Ne l’accorde qu’à une personne de confiance. Continuer ?')


class RemoteTab(ttk.Frame):
    def __init__(self, parent, state_dir: Path, list_drives):
        super().__init__(parent, padding=8)
        self.state_dir = Path(state_dir)
        self.list_drives = list_drives
        self.settings_file = self.state_dir / 'remote.json'
        try:
            settings = json.loads(self.settings_file.read_text('utf-8'))
        except (OSError, ValueError):
            settings = {}
        self.events: queue.Queue = queue.Queue()
        self.loop = asyncio.new_event_loop()
        threading.Thread(target=self.loop.run_forever, daemon=True).start()
        self.share_task = None
        self.receive_task = None
        self.commands = None
        self.files = []
        self.entries = {}
        self.path = ''
        self.pending = []
        self.busy = False

        self.server = tk.StringVar(value=SIGNALING_URL)
        self.server_key = tk.StringVar(value=SERVER_KEY)
        self.full = tk.BooleanVar(value=False)    # jamais mémorisé : à réactiver à chaque fois
        self.minutes = tk.StringVar(value='30')
        self.invite = tk.StringVar()
        self.code = tk.StringVar()
        self.folder = tk.StringVar(value=settings.get('folder', str(Path.home() / 'MobileFTP-Recus')))
        self.status = tk.StringVar(value='Prêt.')
        self.chosen = tk.StringVar(value='Aucun fichier choisi.')
        self._build()
        self.after(100, self._drain)

    def _build(self):
        share = ttk.LabelFrame(self, text='Partager depuis ce PC', padding=6)
        share.pack(fill='x')
        share.columnconfigure(1, weight=1)
        ttk.Label(share, text='Service MobileFTP : prêt pour une invitation chiffrée').grid(
            row=0, column=0, columnspan=4, sticky='w'
        )
        ttk.Button(share, text='Choisir des fichiers', command=self.choose_files).grid(row=1, column=0, sticky='w', pady=3)
        ttk.Label(share, textvariable=self.chosen).grid(row=1, column=1, sticky='w', padx=4)
        ttk.Checkbutton(share, text='Donner accès à tous mes fichiers (lecture seule)', variable=self.full,
                        command=self.confirm_full).grid(row=2, column=0, columnspan=2, sticky='w')
        ttk.Label(share, text='Durée (min)').grid(row=2, column=2)
        ttk.Combobox(share, textvariable=self.minutes, values=('10', '30', '60'), width=5,
                     state='readonly').grid(row=2, column=3, sticky='w', padx=4)
        row = ttk.Frame(share)
        row.grid(row=3, column=0, columnspan=4, sticky='ew', pady=(4, 0))
        self.share_button = ttk.Button(row, text='Créer une invitation', command=self.start_share)
        self.share_button.pack(side='left')
        self.stop_share_button = ttk.Button(row, text='Arrêter le partage', command=self.stop_share, state='disabled')
        self.stop_share_button.pack(side='left', padx=4)
        ttk.Entry(row, textvariable=self.invite, state='readonly').pack(side='left', fill='x', expand=True, padx=4)
        ttk.Button(row, text='Copier', command=self.copy_invite).pack(side='left')
        ttk.Button(row, text='QR', command=self.show_qr).pack(side='left', padx=(4, 0))

        receive = ttk.LabelFrame(self, text='Recevoir sur ce PC', padding=6)
        receive.pack(fill='both', expand=True, pady=(6, 0))
        row = ttk.Frame(receive)
        row.pack(fill='x')
        ttk.Label(row, text='Invitation').pack(side='left')
        ttk.Entry(row, textvariable=self.code).pack(side='left', fill='x', expand=True, padx=4)
        ttk.Button(row, text='Importer un QR', command=self.import_qr).pack(side='left')
        self.connect_button = ttk.Button(row, text='Se connecter', command=self.connect)
        self.connect_button.pack(side='left', padx=(4, 0))
        row = ttk.Frame(receive)
        row.pack(fill='x', pady=3)
        ttk.Label(row, text='Dossier de réception').pack(side='left')
        ttk.Entry(row, textvariable=self.folder).pack(side='left', fill='x', expand=True, padx=4)
        ttk.Button(row, text='Choisir', command=self.choose_folder).pack(side='left')
        row = ttk.Frame(receive)
        row.pack(fill='x')
        ttk.Button(row, text='Dossier parent', command=self.go_up).pack(side='left')
        self.download_button = ttk.Button(row, text='Télécharger la sélection', command=self.download, state='disabled')
        self.download_button.pack(side='left', padx=4)
        self.stop_button = ttk.Button(row, text='Arrêter', command=self.stop_receive, state='disabled')
        self.stop_button.pack(side='left')
        self.resume_button = ttk.Button(row, text='Reprendre', command=self.resume, state='disabled')
        self.resume_button.pack(side='left', padx=4)
        self.progress = ttk.Progressbar(row, maximum=100)
        self.progress.pack(side='left', fill='x', expand=True)
        self.tree = ttk.Treeview(receive, columns=('size',), height=5, selectmode='extended')
        self.tree.heading('#0', text='Fichiers partagés')
        self.tree.heading('size', text='Taille (octets)')
        self.tree.column('size', width=140, anchor='e', stretch=False)
        self.tree.pack(fill='both', expand=True, pady=3)
        self.tree.bind('<Double-1>', self.open_folder)
        ttk.Label(self, textvariable=self.status, wraplength=900).pack(fill='x')

    # --- Partage -----------------------------------------------------
    def choose_files(self):
        files = filedialog.askopenfilenames(title='Fichiers à partager')
        if files:
            self.files = list(files)
            self.chosen.set(f'{len(files)} fichier(s) choisi(s).')

    def confirm_full(self):
        if self.full.get() and not messagebox.askyesno('Accès à tous les fichiers', FULL_WARNING, default='no'):
            self.full.set(False)

    def make_share(self):
        if not self.full.get():
            if not self.files:
                raise rt.RemoteError('Choisis au moins un fichier à partager.')
            return rt.Share(files=self.files)
        drives = self.list_drives() or {}
        roots = {str(k).rstrip(':\\/') or 'Disque': v for k, v in drives.items()} or {'Dossier personnel': Path.home()}
        return rt.Share(roots=roots, excluded=[self.state_dir, Path.home() / '.ssh'])

    def start_share(self):
        if self.share_task and not self.share_task.done():
            return
        try:
            share = self.make_share()
            server = self.server.get().strip()
            rt.check_server_url(server)
        except rt.RemoteError as exc:
            self.status.set(str(exc))
            return
        self.save_settings()
        duration, key = int(self.minutes.get()) * 60, self.server_key.get()

        async def approve(name):
            answer = self.loop.create_future()
            self.events.put(('approve', (name, share.full_access, answer)))
            return await asyncio.wait_for(answer, 240)

        async def run():
            try:
                await rt.host_session(server, share, server_key=key, duration=duration, approve=approve,
                                      on_invite=lambda c: self.events.put(('invite', c)),
                                      log=lambda t: self.events.put(('status', t)))
            except asyncio.CancelledError:
                self.events.put(('status', 'Partage arrêté.'))
                raise
            except Exception as exc:
                self.events.put(('status', f'Partage impossible : {exc or type(exc).__name__}'))
            finally:
                self.events.put(('share-ended', None))

        self.share_button.configure(state='disabled')
        self.stop_share_button.configure(state='normal')
        self.status.set('Création de l’invitation…')
        self.share_task = asyncio.run_coroutine_threadsafe(run(), self.loop)

    def stop_share(self):
        if self.share_task:
            self.share_task.cancel()

    def copy_invite(self):
        if self.invite.get():
            self.clipboard_clear()
            self.clipboard_append(self.invite.get())
            self.status.set('Invitation copiée. Envoie-la uniquement au destinataire.')

    def show_qr(self):
        if not self.invite.get():
            return
        import qrcode
        from PIL import ImageTk
        window = tk.Toplevel(self)
        window.title('Invitation MobileFTP')
        image = ImageTk.PhotoImage(qrcode.make(self.invite.get(), box_size=5, border=4).get_image(), master=window)
        label = ttk.Label(window, image=image)
        label.image = image
        label.pack()

    # --- Réception ---------------------------------------------------
    def choose_folder(self):
        folder = filedialog.askdirectory(title='Dossier de réception')
        if folder:
            self.folder.set(folder)

    def import_qr(self):
        path = filedialog.askopenfilename(filetypes=[('Images', '*.png *.jpg *.jpeg *.bmp *.webp')])
        if not path:
            return
        try:
            import zxingcpp
            from PIL import Image
            with Image.open(path) as image:
                result = zxingcpp.read_barcode(image)
            rt.decode_invite(result.text if result else '')
            self.code.set(result.text)
        except Exception as exc:
            self.status.set(f'QR non reconnu : {exc}')

    def connect(self):
        if self.receive_task and not self.receive_task.done():
            return
        code = self.code.get()
        try:
            rt.decode_invite(code)
        except rt.RemoteError as exc:
            self.status.set(str(exc))
            return
        self.save_settings()
        self.commands = commands = asyncio.Queue()

        async def run():
            try:
                async with rt.Guest(code, socket.gethostname()) as guest:
                    self.events.put(('connected', None))
                    self.events.put(('entries', ('', await guest.list(''))))
                    while True:
                        kind, value = await guest.next_command(commands)
                        if kind == 'list':
                            self.events.put(('entries', (value, await guest.list(value))))
                            continue
                        paths, folder = value
                        for index, path in enumerate(paths, 1):
                            last = [-1]

                            def progress(done, size, path=path, index=index):
                                percent = done * 100 // max(1, size)
                                if percent != last[0]:
                                    last[0] = percent
                                    self.events.put(('progress', (percent, f'{index}/{len(paths)} · {percent}% · {path}')))

                            await guest.download(path, folder, progress)
                            self.events.put(('done-one', path))
                        self.events.put(('done-all', str(folder)))
            except asyncio.CancelledError:
                self.events.put(('status', 'Arrêté. Pour reprendre : demande une nouvelle invitation, connecte-toi, puis Reprendre.'))
                raise
            except Exception as exc:
                self.events.put(('status', f'Erreur : {exc or "délai dépassé"}'))
            finally:
                self.events.put(('receive-ended', commands))

        self.connect_button.configure(state='disabled')
        self.stop_button.configure(state='normal')
        self.status.set('En attente de l’acceptation du partageur…')
        self.receive_task = asyncio.run_coroutine_threadsafe(run(), self.loop)

    def stop_receive(self):
        if self.receive_task:
            self.receive_task.cancel()

    def send_command(self, kind, value):
        if self.commands is not None:
            self.loop.call_soon_threadsafe(self.commands.put_nowait, (kind, value))

    def open_folder(self, _event=None):
        entry = self.entries.get(self.tree.focus())
        if entry and entry['dir'] and not self.busy:
            self.send_command('list', entry['path'])

    def go_up(self):
        if self.path and not self.busy:
            self.send_command('list', self.path.rpartition('/')[0])

    def download(self):
        paths = [self.entries[i]['path'] for i in self.tree.selection() if not self.entries[i]['dir']]
        if not paths:
            self.status.set('Sélectionne au moins un fichier (double-clic pour entrer dans un dossier).')
            return
        self.pending = paths
        self.resume()

    def resume(self):
        if not self.pending or self.commands is None or self.busy:
            return
        self.busy = True
        self.download_button.configure(state='disabled')
        self.resume_button.configure(state='disabled')
        self.send_command('get', (list(self.pending), Path(self.folder.get()).expanduser()))

    # --- Événements (toujours traités dans le fil Tkinter) -----------
    def _drain(self):
        try:
            while True:
                kind, value = self.events.get_nowait()
                self._handle(kind, value)
        except queue.Empty:
            pass
        finally:
            self.after(100, self._drain)

    def _handle(self, kind, value):
        if kind == 'status':
            self.status.set(value)
        elif kind == 'invite':
            self.invite.set(value)
            self.status.set('Invitation prête (10 minutes, usage unique). Envoie-la au destinataire.')
        elif kind == 'approve':
            name, full, answer = value
            scope = 'à TOUS tes fichiers (lecture seule)' if full else 'aux fichiers choisis'
            accepted = messagebox.askyesno('Demande de connexion', f'« {name} » demande l’accès {scope}. Accepter ?', default='no')
            self.loop.call_soon_threadsafe(lambda: None if answer.done() else answer.set_result(accepted))
        elif kind == 'share-ended':
            self.share_task = None
            self.invite.set('')
            self.full.set(False)
            self.share_button.configure(state='normal')
            self.stop_share_button.configure(state='disabled')
        elif kind == 'connected':
            self.status.set('Connecté.')
            self.download_button.configure(state='normal')
            self.resume_button.configure(state='normal' if self.pending else 'disabled')
        elif kind == 'entries':
            self.path, entries = value
            self.tree.delete(*self.tree.get_children())
            self.entries = {}
            for entry in entries:
                label = ('📁 ' if entry['dir'] else '') + entry['name']
                item = self.tree.insert('', 'end', text=label, values=('' if entry['dir'] else entry['size'],))
                self.entries[item] = entry
        elif kind == 'progress':
            self.progress['value'], text = value
            self.status.set(text)
        elif kind == 'done-one':
            if value in self.pending:
                self.pending.remove(value)
        elif kind == 'done-all':
            self.busy = False
            self.download_button.configure(state='normal')
            self.status.set(f'Terminé et vérifié (SHA-256) dans {value}')
        elif kind == 'receive-ended' and value is self.commands:
            self.receive_task = self.commands = None
            self.busy = False
            self.code.set('')
            self.connect_button.configure(state='normal')
            for button in (self.download_button, self.stop_button, self.resume_button):
                button.configure(state='disabled')

    def save_settings(self):
        try:
            self.state_dir.mkdir(parents=True, exist_ok=True)
            self.settings_file.write_text(json.dumps({'server': self.server.get().strip(), 'folder': self.folder.get()}), 'utf-8')
        except OSError:
            pass
