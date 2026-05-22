#!/usr/bin/env bb
;; -*- mode: clojure -*-
#_{:clj-kondo/ignore [:namespace-name-mismatch]}
(ns sandbox
  (:require
   [babashka.cli :as cli]
   [babashka.process :as proc]
   [clojure.java.io :as io]
   [clojure.string :as str])
  (:import
   (java.io ByteArrayOutputStream File OutputStream)))

;;; ----------------------------------------------------------------------------
;;; Configuration

(def vmrun "/Applications/VMware Fusion.app/Contents/Library/vmrun")
(def vdiskmanager "/Applications/VMware Fusion.app/Contents/Library/vmware-vdiskmanager")
(def vmware-dir (str (System/getProperty "user.home") "/Virtual Machines.localized"))
(def base-vm "nixos-sandbox-base")
(def clone-prefix "sandbox-")

(def flake-ref
  (or (System/getenv "SANDBOX_FLAKE")
      (System/getProperty "user.dir")))

(def vm-user
  (or (System/getenv "SANDBOX_USER")
      (System/getenv "USER")
      "user"))

(def known-hosts-file
  (str (System/getProperty "user.home") "/.ssh/known_hosts_sandbox"))

(def ^:dynamic *verbose* false)

;;; ----------------------------------------------------------------------------
;;; UI

(defn eprintln
  [& more]
  (binding [*out* *err*]
    (apply println more)))

(defn say
  [msg]
  (eprintln (str "==> " msg)))

(defn debug
  [msg]
  (when *verbose*
    (eprintln (str "    " msg))))

(defn die
  [msg]
  (eprintln (str "error: " msg))
  (System/exit 1))

;;; ----------------------------------------------------------------------------
;;; Shell helpers

(defn sh!
  [& args]
  (let [result (apply proc/shell {:out :string :err :string :continue true} args)]
    (when-not (zero? (:exit result))
      (die (str "Command failed: " (str/join " " args) "\n" (:err result))))
    (str/trim (:out result))))

(defn- fanout
  "An OutputStream that forwards every write to each of `streams`."
  ^OutputStream [& streams]
  (proxy [OutputStream] []
    (write
      ([x]
       (if (bytes? x)
         (run! (fn [^OutputStream s] (.write s ^bytes x)) streams)
         (run! (fn [^OutputStream s] (.write s (int x))) streams)))
      ([^bytes buf off len]
       (run! (fn [^OutputStream s] (.write s buf off len)) streams)))
    (flush []
      (run! (fn [^OutputStream s] (.flush s)) streams))))

(defn tee
  "Run a process, mirroring its stdout and stderr to ours in real time while
   also capturing each into a string. Returns {:exit :out :err}. The first
   arg may be a `proc/process` opts map (e.g. {:timeout 60000}); remaining
   args are the command and its arguments."
  [& args]
  (let [[opts cmd] (if (map? (first args))
                     [(first args) (rest args)]
                     [{} args])
        p          (apply proc/process
                          (merge opts {:out :stream :err :stream})
                          cmd)
        buf-out    (ByteArrayOutputStream.)
        buf-err    (ByteArrayOutputStream.)
        fo         (future (io/copy (:out p) (fanout System/out buf-out)))
        fe         (future (io/copy (:err p) (fanout System/err buf-err)))
        {:keys [exit]} @p]
    (run! deref [fo fe])
    {:exit exit
     :out  (.toString buf-out "UTF-8")
     :err  (.toString buf-err "UTF-8")}))

;;; ----------------------------------------------------------------------------
;;; VM helpers

(defn vm-name
  [name]
  (let [name (str/replace name #"\.vmwarevm$" "")]
    (if (str/starts-with? name clone-prefix)
      name
      (str clone-prefix name))))

(defn vmx-path
  [name]
  (str vmware-dir "/" name ".vmwarevm/" name ".vmx"))

(defn vm-exists?
  [name]
  (.exists (File. (vmx-path name))))

(defn vmx-mac
  [name]
  (some->> (str/split-lines (slurp (vmx-path name)))
           (filter #(str/includes? % "generatedAddress"))
           (remove #(str/includes? % "Offset"))
           first
           (re-find #"\"([^\"]+)\"")
           second))

(defn vm-ip
  [name]
  (or
   ;; Try VMware Tools first
   (let [result (proc/shell {:out :string :err :string :continue true}
                            vmrun "getGuestIPAddress" (vmx-path name))]
     (when (zero? (:exit result))
       (let [ip (str/trim (:out result))]
         (when (not-empty ip) ip))))
   ;; Fall back to DHCP lease file
   (when-let [mac (vmx-mac name)]
     (let [lease-file "/var/db/vmware/vmnet-dhcpd-vmnet8.leases"]
       (when (.exists (File. lease-file))
         (let [content (slurp lease-file)]
           (->> (re-seq #"lease (\S+) \{[^}]*hardware ethernet ([^;]+);[^}]*\}" content)
                (filter #(= (str/lower-case (second (rest %)))
                            (str/lower-case mac)))
                last
                second)))))))

;;; ----------------------------------------------------------------------------
;;; VMX generation

(defn generate-vmx
  [{:keys [display-name disk-file network-type vmnet]}]
  (let [entries (sorted-map
                 ".encoding"                            "UTF-8"
                 "config.version"                       "8"
                 "virtualHW.version"                    "21"
                 "displayName"                          display-name
                 "guestOS"                              "arm-other-64"
                 "firmware"                             "efi"
                 "numvcpus"                             "4"
                 "memsize"                              "8192"
                 "nvme0.present"                        "TRUE"
                 "nvme0:0.present"                      "TRUE"
                 "nvme0:0.fileName"                     disk-file
                 "ethernet0.present"                    "TRUE"
                 "ethernet0.virtualDev"                 "vmxnet3"
                 "ethernet0.startConnected"             "TRUE"
                 "ethernet0.addressType"                "generated"
                 "ethernet0.connectionType"             (or network-type "nat")
                 "usb.present"                          "TRUE"
                 "usb_xhci.present"                     "TRUE"
                 "tools.syncTime"                       "TRUE"
                 "isolation.tools.copy.disable"         "TRUE"
                 "isolation.tools.paste.disable"        "TRUE"
                 "isolation.tools.dnd.disable"          "TRUE"
                 "isolation.tools.hgfs.disable"         "TRUE"
                 "isolation.tools.unity.disable"        "TRUE"
                 "pciBridge0.present"                   "TRUE"
                 "pciBridge4.present"                   "TRUE"
                 "pciBridge4.virtualDev"                "pcieRootPort"
                 "pciBridge4.functions"                 "8"
                 "pciBridge5.present"                   "TRUE"
                 "pciBridge5.virtualDev"                "pcieRootPort"
                 "pciBridge5.functions"                 "8"
                 "pciBridge6.present"                   "TRUE"
                 "pciBridge6.virtualDev"                "pcieRootPort"
                 "pciBridge6.functions"                 "8"
                 "pciBridge7.present"                   "TRUE"
                 "pciBridge7.virtualDev"                "pcieRootPort"
                 "pciBridge7.functions"                 "8")
        entries (if vmnet
                  (assoc entries "ethernet0.vnet" vmnet)
                  entries)]
    (->> entries
         (map (fn [[k v]] (str k " = " (pr-str v))))
         (str/join "\n"))))

(defn update-vmx!
  [vmx-file updates]
  (let [lines       (str/split-lines (slurp vmx-file))
        update-keys (set (keys updates))
        updated     (mapv (fn [line]
                            (let [k (some->> (re-find #"^([^=]+?)\s*=" line)
                                             second
                                             str/trim)]
                              (if (contains? update-keys k)
                                (str k " = " (pr-str (get updates k)))
                                line)))
                          lines)
        existing    (set (keep #(some->> (re-find #"^([^=]+?)\s*=" %)
                                         second
                                         str/trim)
                               lines))
        new-entries (for [[k v] updates
                          :when (not (contains? existing k))]
                      (str k " = " (pr-str v)))]
    (spit vmx-file (str/join "\n" (concat updated new-entries)))))

;;; ----------------------------------------------------------------------------
;;; Commands

(defn cmd-init
  [_opts]
  (when-not (.exists (File. vmrun))
    (die "VMware Fusion not found."))

  (say (str "Building sandbox disk image from " flake-ref " ..."))
  (sh! "nix" "--extra-experimental-features" "nix-command flakes"
       "build" (str flake-ref "#packages.aarch64-linux.sandbox-image")
       "--out-link" "/tmp/sandbox-image")

  (let [raw-image  "/tmp/sandbox-image/nixos.img"
        bundle-dir (str vmware-dir "/" base-vm ".vmwarevm")
        vmdk-path  (str bundle-dir "/" base-vm ".vmdk")
        vmx-file   (vmx-path base-vm)]

    (when (vm-exists? base-vm)
      (say (str "Removing existing " base-vm "..."))
      (proc/shell {:out :string :err :string :continue true}
                  vmrun "stop" vmx-file "hard")
      (sh! vmrun "deleteVM" vmx-file))

    (say "Creating VM bundle...")
    (sh! "mkdir" "-p" bundle-dir)

    (say "Converting raw image to VMDK...")
    (sh! "qemu-img" "convert" "-f" "raw" "-O" "vmdk" raw-image vmdk-path)

    (say "Generating VMX configuration...")
    (spit vmx-file (generate-vmx {:display-name base-vm
                                  :disk-file    (str base-vm ".vmdk")
                                  :network-type "nat"}))

    (say (str "Base VM '" base-vm "' created. Use 'sandbox clone <name>' to create instances."))))

(defn cmd-clone
  [{{:keys [name bridge nat vmnet]} :opts}]
  (let [full-name (vm-name name)
        src-vmx   (vmx-path base-vm)
        dst-vmx   (vmx-path full-name)]

    (when-not (vm-exists? base-vm)
      (die (str "Base VM '" base-vm "' not found. Run 'sandbox init' first.")))

    (when (vm-exists? full-name)
      (die (str "VM '" full-name "' already exists.")))

    (say (str "Cloning " base-vm " → " full-name "..."))
    (sh! vmrun "clone" src-vmx dst-vmx "full" (str "-cloneName=" full-name))

    (when (or bridge nat vmnet)
      (let [net-type (cond nat "nat" vmnet "custom" bridge "bridged")]
        (update-vmx! dst-vmx
                     (cond-> {"ethernet0.connectionType" net-type}
                       vmnet (assoc "ethernet0.vnet" vmnet)))))

    (say "Starting VM...")
    (sh! vmrun "start" dst-vmx "nogui")

    (say "Waiting for SSH...")
    (Thread/sleep 3000) ;; wait for VMX to populate MAC and DHCP to assign
    (let [ip (loop [attempts 0]
               (let [ip (vm-ip full-name)]
                 (debug (str "attempt " attempts " ip=" ip))
                 (if (and ip
                          (zero? (:exit (proc/shell {:out :string :err :string :continue true}
                                                    "ssh" "-o" "StrictHostKeyChecking=no"
                                                    "-o" "UserKnownHostsFile=/dev/null"
                                                    "-o" "ConnectTimeout=2"
                                                    (str vm-user "@" ip) "true"))))
                   ip
                   (if (>= attempts 30)
                     (die "Timed out waiting for SSH.")
                     (do (Thread/sleep 2000)
                         (recur (inc attempts)))))))]
      (say (str "Sandbox '" name "' ready at " ip))
      (say "Creating initial snapshot...")
      (sh! vmrun "snapshot" dst-vmx "clean"))))

(defn cmd-list
  [_opts]
  (let [vm-dir  (File. vmware-dir)
        bundles (->> (.listFiles vm-dir)
                     (filter #(str/starts-with? (.getName %) clone-prefix))
                     (filter #(str/ends-with? (.getName %) ".vmwarevm"))
                     sort)
        running (set (some->> (sh! vmrun "list")
                              str/split-lines
                              rest
                              (map str/trim)))]
    (doseq [bundle bundles]
      (let [name   (str/replace (.getName bundle) ".vmwarevm" "")
            vmx    (str (.getPath bundle) "/" name ".vmx")
            status (if (contains? running vmx) "running" "stopped")]
        (println (format "%-30s %s" name status))))))

(defn cmd-start
  [{{:keys [name]} :opts}]
  (sh! vmrun "start" (vmx-path (vm-name name)) "nogui")
  (say (str "Started " (vm-name name))))

(defn cmd-stop
  [{{:keys [name]} :opts}]
  (sh! vmrun "stop" (vmx-path (vm-name name)) "soft")
  (say (str "Stopped " (vm-name name))))

(defn cmd-restart
  [{{:keys [name]} :opts}]
  (sh! vmrun "reset" (vmx-path (vm-name name)) "soft")
  (say (str "Restarted " (vm-name name))))

(defn cmd-ssh
  [{{:keys [name]} :opts args :args}]
  (let [ip (vm-ip (vm-name name))]
    (when (nil? ip)
      (die "VM has no IP. Is it running?"))
    (apply proc/exec "ssh" (str vm-user "@" ip) "--" args)))

(defn cmd-proxy
  [{{:keys [name port]} :opts}]
  (let [ip (vm-ip (vm-name name))]
    (when (nil? ip)
      (die (str "VM '" name "' has no IP. Is it running?")))
    (proc/exec "/usr/bin/nc" ip (or port "22"))))

(defn cmd-snapshot
  [{{:keys [name label]} :opts}]
  (let [label (or label (str "snap-" (System/currentTimeMillis)))]
    (sh! vmrun "snapshot" (vmx-path (vm-name name)) label)
    (say (str "Snapshot '" label "' created."))))

(defn cmd-rollback
  [{{:keys [name label]} :opts}]
  (sh! vmrun "revertToSnapshot" (vmx-path (vm-name name)) label)
  (say (str "Rolled back to '" label "'.")))

(defn cmd-snapshots
  [{{:keys [name]} :opts}]
  (println (sh! vmrun "listSnapshots" (vmx-path (vm-name name)))))

(defn cmd-share
  [{{:keys [name path]} :opts}]
  (let [vmx         (vmx-path (vm-name name))
        folder-name (last (str/split path #"/"))]
    (update-vmx! vmx {"isolation.tools.hgfs.disable" "FALSE"})
    (sh! vmrun "enableSharedFolders" vmx)
    (sh! vmrun "addSharedFolder" vmx folder-name path)
    (sh! vmrun "setSharedFolderState" vmx folder-name path "readonly")
    (say (str "Shared '" path "' as '/mnt/hgfs/" folder-name "' (read-only)."))))

(defn cmd-unshare
  [{{:keys [name path]} :opts}]
  (let [vmx (vmx-path (vm-name name))]
    (if path
      (let [folder-name (last (str/split path #"/"))]
        (sh! vmrun "removeSharedFolder" vmx folder-name)
        (say (str "Removed shared folder '" folder-name "'.")))
      (do
        (sh! vmrun "disableSharedFolders" vmx)
        (update-vmx! vmx {"isolation.tools.hgfs.disable" "TRUE"})
        (say "Disabled all shared folders.")))))

(defn remove-known-host
  [name]
  (when (.exists (File. known-hosts-file))
    (proc/shell {:out :string :err :string :continue true}
                "ssh-keygen" "-R" name "-f" known-hosts-file)))

(defn cmd-destroy
  [{{:keys [name]} :opts}]
  (let [full-name (vm-name name)]
    (when-not (vm-exists? full-name)
      (die (str "VM '" full-name "' not found.")))
    (proc/shell {:out :string :err :string :continue true}
                vmrun "stop" (vmx-path full-name) "hard")
    (sh! vmrun "deleteVM" (vmx-path full-name))
    (remove-known-host full-name)
    (say (str "Destroyed " full-name "."))))

(defn existing-vm-names
  []
  (let [dir (File. vmware-dir)]
    (if (.isDirectory dir)
      (into #{}
            (comp (filter #(.isDirectory %))
                  (map #(.getName %))
                  (filter #(str/ends-with? % ".vmwarevm"))
                  (map #(str/replace % #"\.vmwarevm$" ""))
                  (filter #(str/starts-with? % clone-prefix)))
            (.listFiles dir))
      #{})))

(defn known-hosts-sandbox-entries
  []
  (when (.exists (File. known-hosts-file))
    (into []
          (comp (remove #(or (str/blank? %) (str/starts-with? % "#")))
                (map #(first (str/split % #"\s+")))
                (mapcat #(str/split % #","))
                (filter #(str/starts-with? % clone-prefix))
                (distinct))
          (str/split-lines (slurp known-hosts-file)))))

(defn cmd-clean
  [_]
  (let [existing (existing-vm-names)
        orphans  (into [] (remove existing) (known-hosts-sandbox-entries))]
    (if (empty? orphans)
      (say "No orphaned entries in known_hosts_sandbox.")
      (doseq [name orphans]
        (remove-known-host name)
        (say (str "Removed known_hosts entry: " name))))))

(defn cmd-rebuild
  [{{:keys [name]} :opts}]
  (let [full (vm-name name)]
    (when (nil? (vm-ip full))
      (die "VM has no IP. Is it running?"))
    (say (str "Rebuilding " full " via SSH (flake: " flake-ref ") ..."))
    ;; Target the `sandbox-*` alias so nixos-rebuild's ssh picks up our
    ;; Host sandbox-* config (ProxyCommand for dynamic IP, accept-new on a
    ;; dedicated known_hosts file) instead of stamping bare IPs into the
    ;; main known_hosts.
    (let [{:keys [exit]}
          (tee "nixos-rebuild" "switch"
               "--flake" (str flake-ref "#sandbox")
               "--target-host" (str vm-user "@" full)
               "--sudo")]
      (when-not (zero? exit)
        (die (str "Rebuild failed (exit " exit ")"))))))

;;; ----------------------------------------------------------------------------
;;; Dispatch

(def name-spec
  {:name {:desc "VM name" :require true :coerce :string}})

(def table
  [{:cmds ["init"]
    :fn   cmd-init
    :desc "Build image, convert, and create base VM"}

   {:cmds ["clone"]
    :fn   cmd-clone
    :desc "Clone base VM for a project"
    :spec (merge name-spec
                 {:bridge {:desc "Use bridged networking" :coerce :boolean}
                  :nat    {:desc "Use NAT networking" :coerce :boolean}
                  :vmnet  {:desc "Custom vmnet for VLAN bridging" :coerce :string}})
    :args->opts [:name]}

   {:cmds ["list"]
    :fn   cmd-list
    :desc "List sandbox VMs"}

   {:cmds ["start"]
    :fn   cmd-start
    :desc "Start a VM"
    :spec name-spec
    :args->opts [:name]}

   {:cmds ["stop"]
    :fn   cmd-stop
    :desc "Stop a VM"
    :spec name-spec
    :args->opts [:name]}

   {:cmds ["restart"]
    :fn   cmd-restart
    :desc "Reboot a VM via VMware Tools"
    :spec name-spec
    :args->opts [:name]}

   {:cmds ["ssh"]
    :fn   cmd-ssh
    :desc "SSH into a running VM"
    :spec name-spec
    :args->opts [:name]}

   {:cmds ["proxy"]
    :fn   cmd-proxy
    :desc "ProxyCommand helper: resolve VM name and pipe TCP to it"
    :spec (merge name-spec {:port {:desc "Port (default 22)" :coerce :string}})
    :args->opts [:name :port]}

   {:cmds ["snapshot"]
    :fn   cmd-snapshot
    :desc "Create a snapshot"
    :spec (merge name-spec {:label {:desc "Snapshot label" :coerce :string}})
    :args->opts [:name :label]}

   {:cmds ["rollback"]
    :fn   cmd-rollback
    :desc "Rollback to a snapshot"
    :spec (merge name-spec {:label {:desc "Snapshot label" :require true :coerce :string}})
    :args->opts [:name :label]}

   {:cmds ["snapshots"]
    :fn   cmd-snapshots
    :desc "List snapshots"
    :spec name-spec
    :args->opts [:name]}

   {:cmds ["share"]
    :fn   cmd-share
    :desc "Add read-only shared folder"
    :spec (merge name-spec {:path {:desc "Host path to share" :require true :coerce :string}})
    :args->opts [:name :path]}

   {:cmds ["unshare"]
    :fn   cmd-unshare
    :desc "Remove shared folder(s)"
    :spec (merge name-spec {:path {:desc "Host path to remove" :coerce :string}})
    :args->opts [:name :path]}

   {:cmds ["destroy"]
    :fn   cmd-destroy
    :desc "Delete a VM permanently"
    :spec name-spec
    :args->opts [:name]}

   {:cmds ["clean"]
    :fn   cmd-clean
    :desc "Prune orphaned ~/.ssh/known_hosts_sandbox entries"}

   {:cmds ["rebuild"]
    :fn   cmd-rebuild
    :desc "nixos-rebuild switch over SSH"
    :spec name-spec
    :args->opts [:name]}

   {:cmds []
    :fn   (fn [_]
            (println "Usage: sandbox <command> [args]")
            (println)
            (println "Commands:")
            (doseq [{:keys [cmds desc]} (butlast table)]
              (println (format "  %-12s %s" (str/join " " cmds) desc))))}])

(let [args    *command-line-args*
      verbose (some #{"--verbose" "-v"} args)
      args    (remove #{"--verbose" "-v"} args)]
  (binding [*verbose* (boolean verbose)]
    (cli/dispatch table args
                  {:error-fn (fn [{:keys [msg]}]
                               (die msg))})))
