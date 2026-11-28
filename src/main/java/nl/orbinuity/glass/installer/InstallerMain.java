package nl.orbinuity.glass.installer;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GraphicsEnvironment;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import javax.swing.BorderFactory;
import javax.swing.ButtonGroup;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.JRadioButton;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.UIManager;

public final class InstallerMain {
    public static final String PUBLIC_MAVEN_URL = "https://maven.orbinuity.nl";
    public static final String PUBLIC_VERSIONS_URL = "https://data.orbinuity.nl/glass/versions.json";
    private static final String MOJANG_MANIFEST_URL = "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json";
    private static final String FALLBACK_MC_MAVEN = "https://piston-maven.moongarden.dev";

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(20))
            .build();

    public record ArtifactInfo(String maven, String path, String sha1, long size) {}

    public record VersionEntry(
            String glassVersion,
            String mcVersion,
            String mainClass,
            String serverMainClass,
            ArtifactInfo loader,
            ArtifactInfo wrapper,
            ArtifactInfo clientPatches,
            ArtifactInfo serverPatches,
            boolean isLatest
    ) {
        @Override
        public String toString() {
            return glassVersion + " (Minecraft " + mcVersion + ")" + (isLatest ? " — Latest" : "");
        }
    }

    private InstallerMain() {}

    public static void main(String[] args) throws Exception {
        String mavenUrl = normalizeBaseUrl(System.getProperty("glass.mavenUrl", PUBLIC_MAVEN_URL));
        String versionsUrl = normalizeTargetUrl(System.getProperty("glass.versionsUrl", PUBLIC_VERSIONS_URL));
        Boolean serverMode = null;
        Path targetDir = null;
        String requestedVersion = "latest";
        boolean createProfile = true;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--server" -> serverMode = Boolean.TRUE;
                case "--client" -> serverMode = Boolean.FALSE;
                case "--dir" -> {
                    if (i + 1 < args.length) targetDir = Path.of(args[++i]).toAbsolutePath().normalize();
                }
                case "--version" -> {
                    if (i + 1 < args.length) requestedVersion = args[++i];
                }
                case "--no-profile" -> createProfile = false;
                case "--maven-url" -> {
                    if (i + 1 < args.length) mavenUrl = normalizeBaseUrl(args[++i]);
                }
                case "--versions-url" -> {
                    if (i + 1 < args.length) versionsUrl = normalizeTargetUrl(args[++i]);
                }
                case "--help", "-h" -> {
                    printCliHelp();
                    return;
                }
            }
        }

        if (serverMode != null) {
            runCli(serverMode, targetDir, requestedVersion, createProfile, mavenUrl, versionsUrl);
            return;
        }

        if (GraphicsEnvironment.isHeadless()) {
            printCliHelp();
            return;
        }

        String finalMavenUrl = mavenUrl;
        String finalVersionsUrl = versionsUrl;
        SwingUtilities.invokeLater(() -> openGui(finalMavenUrl, finalVersionsUrl));
    }

    private static void printCliHelp() {
        System.out.println("Glass Universal Installer");
        System.out.println("GUI mode:  java -jar glass-installer.jar");
        System.out.println("Client:    java -jar glass-installer.jar --client [--dir ~/.minecraft] [--version latest] [--no-profile]");
        System.out.println("Server:    java -jar glass-installer.jar --server [--dir ./glass-server] [--version latest]");
    }

    private static void runCli(
            boolean serverMode,
            Path customDir,
            String requestedVersion,
            boolean createProfile,
            String mavenUrl,
            String versionsUrl
    ) throws Exception {
        Consumer<String> log = System.out::println;
        log.accept("Fetching Glass versions from " + versionsUrl + " ...");
        List<VersionEntry> versions = fetchVersions(versionsUrl);
        if (versions.isEmpty()) {
            throw new IllegalStateException("No versions found in versions.json");
        }

        VersionEntry chosen = null;
        if ("latest".equalsIgnoreCase(requestedVersion)) {
            chosen = versions.stream().filter(VersionEntry::isLatest).findFirst().orElse(versions.get(0));
        } else {
            for (VersionEntry v : versions) {
                if (v.glassVersion().equalsIgnoreCase(requestedVersion)) {
                    chosen = v;
                    break;
                }
            }
        }
        if (chosen == null) {
            throw new IllegalArgumentException("Glass version '" + requestedVersion + "' not found.");
        }

        if (serverMode) {
            Path dir = customDir != null ? customDir : Path.of("glass-server").toAbsolutePath().normalize();
            installServer(chosen, dir, mavenUrl, log);
        } else {
            Path dir = customDir != null ? customDir : getDefaultMinecraftDir();
            installClient(chosen, dir, createProfile, mavenUrl, log);
        }
    }

    private static void openGui(String mavenUrl, String versionsUrl) {
        try {
            UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
        } catch (Exception ignored) {
        }

        Color bgDark = new Color(0x10, 0x12, 0x18);
        Color panelDark = new Color(0x1A, 0x1D, 0x26);
        Color accent = new Color(0x38, 0xBD, 0xF8);
        Color textLight = new Color(0xF1, 0xF5, 0xF9);
        Color textMuted = new Color(0x94, 0xA3, 0xB8);

        JFrame frame = new JFrame("Glass Mod Loader — Universal Installer");
        frame.setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        frame.setSize(560, 420);
        frame.setMinimumSize(new Dimension(500, 380));
        frame.setLocationRelativeTo(null);

        JPanel root = new JPanel(new BorderLayout(0, 10));
        root.setBackground(bgDark);
        root.setBorder(BorderFactory.createEmptyBorder(14, 16, 14, 16));

        JPanel header = new JPanel(new BorderLayout(0, 2));
        header.setOpaque(false);
        JLabel title = new JLabel("Glass Mod Loader");
        title.setForeground(textLight);
        title.setFont(title.getFont().deriveFont(Font.BOLD, 20f));
        JLabel subtitle = new JLabel("Install any version of Glass for Client or Dedicated Server");
        subtitle.setForeground(textMuted);
        header.add(title, BorderLayout.NORTH);
        header.add(subtitle, BorderLayout.SOUTH);
        root.add(header, BorderLayout.NORTH);

        JPanel form = new JPanel(new GridBagLayout());
        form.setBackground(panelDark);
        form.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(new Color(0x33, 0x41, 0x55)),
                BorderFactory.createEmptyBorder(12, 14, 12, 14)
        ));

        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(5, 4, 5, 4);
        gbc.fill = GridBagConstraints.HORIZONTAL;

        gbc.gridx = 0; gbc.gridy = 0; gbc.weightx = 0;
        JLabel modeLabel = new JLabel("Install Target:");
        modeLabel.setForeground(textLight);
        form.add(modeLabel, gbc);

        JRadioButton clientRadio = new JRadioButton("Client (Minecraft Launcher)", true);
        JRadioButton serverRadio = new JRadioButton("Dedicated Server", false);
        for (JRadioButton rb : new JRadioButton[]{clientRadio, serverRadio}) {
            rb.setOpaque(false);
            rb.setForeground(textLight);
        }
        ButtonGroup modeGroup = new ButtonGroup();
        modeGroup.add(clientRadio);
        modeGroup.add(serverRadio);

        JPanel modePanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 0));
        modePanel.setOpaque(false);
        modePanel.add(clientRadio);
        modePanel.add(serverRadio);
        gbc.gridx = 1; gbc.gridy = 0; gbc.weightx = 1.0; gbc.gridwidth = 2;
        form.add(modePanel, gbc);

        gbc.gridx = 0; gbc.gridy = 1; gbc.weightx = 0; gbc.gridwidth = 1;
        JLabel verLabel = new JLabel("Glass Version:");
        verLabel.setForeground(textLight);
        form.add(verLabel, gbc);

        JComboBox<VersionEntry> versionCombo = new JComboBox<>();
        gbc.gridx = 1; gbc.gridy = 1; gbc.weightx = 1.0;
        form.add(versionCombo, gbc);

        JButton refreshBtn = new JButton("Refresh");
        gbc.gridx = 2; gbc.gridy = 1; gbc.weightx = 0;
        form.add(refreshBtn, gbc);

        gbc.gridx = 0; gbc.gridy = 2; gbc.weightx = 0;
        JLabel dirLabel = new JLabel("Directory:");
        dirLabel.setForeground(textLight);
        form.add(dirLabel, gbc);

        Path defaultClientDir = getDefaultMinecraftDir();
        Path defaultServerDir = Path.of("glass-server").toAbsolutePath().normalize();

        JTextField dirField = new JTextField(defaultClientDir.toString());
        gbc.gridx = 1; gbc.gridy = 2; gbc.weightx = 1.0;
        form.add(dirField, gbc);

        JButton browseBtn = new JButton("Browse...");
        gbc.gridx = 2; gbc.gridy = 2; gbc.weightx = 0;
        form.add(browseBtn, gbc);

        JCheckBox profileCheck = new JCheckBox("Create profile in Official Minecraft Launcher", true);
        profileCheck.setOpaque(false);
        profileCheck.setForeground(textLight);
        gbc.gridx = 1; gbc.gridy = 3; gbc.weightx = 1.0; gbc.gridwidth = 2;
        form.add(profileCheck, gbc);

        JTextArea logArea = new JTextArea(6, 40);
        logArea.setEditable(false);
        logArea.setBackground(new Color(0x0F, 0x17, 0x2A));
        logArea.setForeground(new Color(0xE2, 0xE8, 0xF0));
        logArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        JScrollPane logScroll = new JScrollPane(logArea);
        logScroll.setBorder(BorderFactory.createLineBorder(new Color(0x33, 0x41, 0x55)));
        gbc.gridx = 0; gbc.gridy = 4; gbc.gridwidth = 3; gbc.weighty = 1.0;
        gbc.fill = GridBagConstraints.BOTH;
        form.add(logScroll, gbc);

        root.add(form, BorderLayout.CENTER);

        JPanel footer = new JPanel(new BorderLayout(10, 0));
        footer.setOpaque(false);

        JProgressBar progressBar = new JProgressBar();
        progressBar.setStringPainted(true);
        progressBar.setString("Ready");

        JButton installBtn = new JButton("Install Glass");
        installBtn.setBackground(accent);
        installBtn.setFont(installBtn.getFont().deriveFont(Font.BOLD, 13f));
        installBtn.setPreferredSize(new Dimension(150, 32));
        installBtn.setEnabled(false);

        footer.add(progressBar, BorderLayout.CENTER);
        footer.add(installBtn, BorderLayout.EAST);
        root.add(footer, BorderLayout.SOUTH);

        Consumer<String> appendLog = msg -> SwingUtilities.invokeLater(() -> {
            logArea.append(msg + "\n");
            logArea.setCaretPosition(logArea.getDocument().getLength());
        });

        clientRadio.addActionListener(e -> {
            profileCheck.setEnabled(true);
            if (dirField.getText().trim().equals(defaultServerDir.toString())) {
                dirField.setText(defaultClientDir.toString());
            }
        });

        serverRadio.addActionListener(e -> {
            profileCheck.setEnabled(false);
            if (dirField.getText().trim().equals(defaultClientDir.toString())) {
                dirField.setText(defaultServerDir.toString());
            }
        });

        browseBtn.addActionListener(e -> {
            JFileChooser chooser = new JFileChooser(dirField.getText().trim());
            chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            if (chooser.showOpenDialog(frame) == JFileChooser.APPROVE_OPTION) {
                dirField.setText(chooser.getSelectedFile().toPath().toAbsolutePath().normalize().toString());
            }
        });

        Runnable loadVersionsTask = () -> {
            refreshBtn.setEnabled(false);
            installBtn.setEnabled(false);
            progressBar.setIndeterminate(true);
            progressBar.setString("Loading versions...");
            new Thread(() -> {
                try {
                    List<VersionEntry> list = fetchVersions(versionsUrl);
                    SwingUtilities.invokeLater(() -> {
                        versionCombo.removeAllItems();
                        for (VersionEntry v : list) {
                            versionCombo.addItem(v);
                        }
                        progressBar.setIndeterminate(false);
                        progressBar.setString("Loaded " + list.size() + " version(s)");
                        refreshBtn.setEnabled(true);
                        installBtn.setEnabled(!list.isEmpty());
                        appendLog.accept("Loaded " + list.size() + " version(s) from " + versionsUrl);
                    });
                } catch (Exception ex) {
                    SwingUtilities.invokeLater(() -> {
                        progressBar.setIndeterminate(false);
                        progressBar.setString("Failed to fetch versions");
                        refreshBtn.setEnabled(true);
                        appendLog.accept("ERROR fetching versions: " + ex.getMessage());
                    });
                }
            }, "GlassVersionFetcher").start();
        };

        refreshBtn.addActionListener(e -> loadVersionsTask.run());

        installBtn.addActionListener(e -> {
            VersionEntry selected = (VersionEntry) versionCombo.getSelectedItem();
            if (selected == null) return;
            Path target = Path.of(dirField.getText().trim()).toAbsolutePath().normalize();
            boolean isServer = serverRadio.isSelected();
            boolean makeProfile = profileCheck.isSelected();

            installBtn.setEnabled(false);
            refreshBtn.setEnabled(false);
            clientRadio.setEnabled(false);
            serverRadio.setEnabled(false);
            progressBar.setIndeterminate(true);
            progressBar.setString("Installing Glass " + selected.glassVersion() + "...");

            new Thread(() -> {
                try {
                    if (isServer) {
                        installServer(selected, target, mavenUrl, appendLog);
                    } else {
                        installClient(selected, target, makeProfile, mavenUrl, appendLog);
                    }
                    SwingUtilities.invokeLater(() -> {
                        progressBar.setIndeterminate(false);
                        progressBar.setValue(100);
                        progressBar.setString("Installation complete!");
                        JOptionPane.showMessageDialog(
                                frame,
                                isServer
                                        ? "Glass Server " + selected.glassVersion() + " installed!\nStart it with run.sh / run.bat or glass-server-launch.jar."
                                        : "Glass " + selected.glassVersion() + " installed for Minecraft " + selected.mcVersion() + "!\nOpen your Minecraft Launcher and press Play.",
                                "Glass Installed",
                                JOptionPane.INFORMATION_MESSAGE
                        );
                    });
                } catch (Exception ex) {
                    appendLog.accept("ERROR: " + ex.getMessage());
                    SwingUtilities.invokeLater(() -> {
                        progressBar.setIndeterminate(false);
                        progressBar.setString("Installation failed");
                        JOptionPane.showMessageDialog(frame, ex.toString(), "Installation Error", JOptionPane.ERROR_MESSAGE);
                    });
                } finally {
                    SwingUtilities.invokeLater(() -> {
                        installBtn.setEnabled(true);
                        refreshBtn.setEnabled(true);
                        clientRadio.setEnabled(true);
                        serverRadio.setEnabled(true);
                    });
                }
            }, "GlassInstallerWorker").start();
        });

        frame.setContentPane(root);
        frame.setVisible(true);
        loadVersionsTask.run();
    }

    public static void installClient(
            VersionEntry v,
            Path mcDir,
            boolean createProfile,
            String mavenBaseUrl,
            Consumer<String> log
    ) throws Exception {
        log.accept("Installing Glass Client " + v.glassVersion() + " (MC " + v.mcVersion() + ") into " + mcDir);
        Files.createDirectories(mcDir.resolve("libraries"));
        Files.createDirectories(mcDir.resolve("mods"));

        Path vanillaJsonPath = mcDir.resolve("versions").resolve(v.mcVersion()).resolve(v.mcVersion() + ".json");
        if (!Files.isRegularFile(vanillaJsonPath)) {
            log.accept("Downloading vanilla Minecraft " + v.mcVersion() + " metadata...");
            String versionJsonUrl = findMojangVersionJsonUrl(v.mcVersion());
            Files.createDirectories(vanillaJsonPath.getParent());
            Files.write(vanillaJsonPath, fetchBytes(versionJsonUrl));
        }

        Path libsDir = mcDir.resolve("libraries");
        downloadArtifact(mavenBaseUrl, v.wrapper(), libsDir, log);
        downloadArtifact(mavenBaseUrl, v.loader(), libsDir, log);
        downloadArtifact(mavenBaseUrl, v.clientPatches(), libsDir, log);

        String versionId = "glass-" + v.mcVersion() + "-" + v.glassVersion();
        Path customVerDir = mcDir.resolve("versions").resolve(versionId);
        Files.createDirectories(customVerDir);

        String remoteJsonBase = mavenBaseUrl.startsWith("http") ? mavenBaseUrl : PUBLIC_MAVEN_URL;
        String nowIso = OffsetDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);

        Map<String, Object> versionJson = new LinkedHashMap<>();
        versionJson.put("id", versionId);
        versionJson.put("inheritsFrom", v.mcVersion());
        versionJson.put("releaseTime", nowIso);
        versionJson.put("time", nowIso);
        versionJson.put("type", "release");
        versionJson.put("mainClass", v.mainClass());

        List<Object> libraries = new ArrayList<>();
        libraries.add(buildMojangLibraryEntry(v.wrapper(), remoteJsonBase));
        libraries.add(buildMojangLibraryEntry(v.loader(), remoteJsonBase));
        libraries.add(buildMojangLibraryEntry(v.clientPatches(), remoteJsonBase));
        versionJson.put("libraries", libraries);

        Path versionJsonFile = customVerDir.resolve(versionId + ".json");
        Files.writeString(versionJsonFile, MiniJson.stringify(versionJson), StandardCharsets.UTF_8);
        log.accept("Wrote launcher version -> " + versionJsonFile.getFileName());

        if (createProfile) {
            updateLauncherProfiles(mcDir.resolve("launcher_profiles.json"), v.mcVersion(), versionId, nowIso, log);
            Path msStoreProfiles = mcDir.resolve("launcher_profiles_microsoft_store.json");
            if (Files.isRegularFile(msStoreProfiles)) {
                updateLauncherProfiles(msStoreProfiles, v.mcVersion(), versionId, nowIso, log);
            }
        }

        log.accept("Done! Glass Client " + v.glassVersion() + " is ready.");
    }

    public static void installServer(
            VersionEntry v,
            Path serverDir,
            String mavenBaseUrl,
            Consumer<String> log
    ) throws Exception {
        log.accept("Installing Glass Server " + v.glassVersion() + " (MC " + v.mcVersion() + ") into " + serverDir);
        Path libsDir = serverDir.resolve("libraries");
        Files.createDirectories(libsDir);
        Files.createDirectories(serverDir.resolve("mods"));

        String relServerJar = "libraries/net/minecraft/server/" + v.mcVersion() + "/server-" + v.mcVersion() + ".jar";
        Path vanillaServerPath = serverDir.resolve(relServerJar);
        downloadVanillaServerJar(v.mcVersion(), vanillaServerPath, log);

        downloadArtifact(mavenBaseUrl, v.wrapper(), libsDir, log);
        downloadArtifact(mavenBaseUrl, v.loader(), libsDir, log);
        downloadArtifact(mavenBaseUrl, v.serverPatches(), libsDir, log);

        Path launchJar = serverDir.resolve("glass-server-launch.jar");
        String cp = String.join(" ",
                "libraries/" + v.wrapper().path(),
                "libraries/" + v.loader().path(),
                "libraries/" + v.serverPatches().path(),
                relServerJar
        );

        Manifest mf = new Manifest();
        mf.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        mf.getMainAttributes().put(Attributes.Name.MAIN_CLASS, v.serverMainClass());
        mf.getMainAttributes().put(Attributes.Name.CLASS_PATH, cp);

        try (JarOutputStream jos = new JarOutputStream(new BufferedOutputStream(Files.newOutputStream(launchJar)), mf)) {
            jos.flush();
        }
        log.accept("Generated " + launchJar.getFileName());

        Path jvmArgsFile = serverDir.resolve("user_jvm_args.txt");
        if (!Files.exists(jvmArgsFile)) {
            Files.writeString(
                    jvmArgsFile,
                    "# Glass Server JVM Arguments\n-Xmx4G\n",
                    StandardCharsets.UTF_8
            );
        }

        String runScript = "#!/usr/bin/env sh\n"
                + "cd \"$(dirname \"$0\")\"\n"
                + "JAVA_BIN=\"java\"\n"
                + "if ! java -version 2>&1 | grep -qE '\"(2[5-9]|[3-9][0-9])\\.'; then\n"
                + "  for bin in /usr/lib/jvm/java-25-openjdk/bin/java /usr/lib/jvm/*/bin/java; do\n"
                + "    if [ -x \"$bin\" ] && \"$bin\" -version 2>&1 | grep -qE '\"(2[5-9]|[3-9][0-9])\\.'; then\n"
                + "      JAVA_BIN=\"$bin\"\n"
                + "      break\n"
                + "    fi\n"
                + "  done\n"
                + "fi\n"
                + "exec \"$JAVA_BIN\" @user_jvm_args.txt --enable-native-access=ALL-UNNAMED -jar glass-server-launch.jar nogui \"$@\"\n";

        Path runSh = serverDir.resolve("run.sh");
        Files.writeString(runSh, runScript, StandardCharsets.UTF_8);
        try {
            Files.setPosixFilePermissions(runSh, EnumSet.of(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE,
                    PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_EXECUTE,
                    PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_EXECUTE
            ));
        } catch (UnsupportedOperationException ignored) {
        }

        Path runBat = serverDir.resolve("run.bat");
        Files.writeString(
                runBat,
                "@echo off\r\ncd /d \"%~dp0\"\r\njava @user_jvm_args.txt --enable-native-access=ALL-UNNAMED -jar glass-server-launch.jar nogui %*\r\npause\r\n",
                StandardCharsets.UTF_8
        );

        log.accept("Generated run.sh, run.bat, and user_jvm_args.txt.");
        log.accept("Done! Start your server with ./run.sh (or run.bat on Windows).");
    }

    private static Map<String, Object> buildMojangLibraryEntry(ArtifactInfo art, String remoteJsonBase) {
        Map<String, Object> artifact = new LinkedHashMap<>();
        artifact.put("path", art.path());
        artifact.put("url", remoteJsonBase + "/" + art.path());
        artifact.put("sha1", art.sha1());
        artifact.put("size", art.size());

        Map<String, Object> downloads = new LinkedHashMap<>();
        downloads.put("artifact", artifact);

        Map<String, Object> lib = new LinkedHashMap<>();
        lib.put("name", art.maven());
        lib.put("downloads", downloads);
        return lib;
    }

    @SuppressWarnings("unchecked")
    private static void updateLauncherProfiles(
            Path profilesFile,
            String mcVersion,
            String versionId,
            String nowIso,
            Consumer<String> log
    ) throws IOException {
        Map<String, Object> root;
        if (Files.isRegularFile(profilesFile)) {
            root = MiniJson.parseObject(Files.readString(profilesFile, StandardCharsets.UTF_8));
        } else {
            root = new LinkedHashMap<>();
            root.put("profiles", new LinkedHashMap<String, Object>());
            root.put("version", 3L);
        }

        Object profilesObj = root.get("profiles");
        Map<String, Object> profiles;
        if (profilesObj instanceof Map<?, ?>) {
            profiles = (Map<String, Object>) profilesObj;
        } else {
            profiles = new LinkedHashMap<>();
            root.put("profiles", profiles);
        }

        String profileKey = "glass-" + mcVersion;
        Map<String, Object> profile = new LinkedHashMap<>();
        if (profiles.get(profileKey) instanceof Map<?, ?> existing) {
            profile.putAll((Map<String, Object>) existing);
        } else {
            profile.put("created", nowIso);
        }
        profile.put("name", "Glass " + mcVersion);
        profile.put("type", "custom");
        profile.put("lastUsed", nowIso);
        profile.put("lastVersionId", versionId);
        profile.putIfAbsent("icon", "Glass");

        profiles.put(profileKey, profile);
        Files.writeString(profilesFile, MiniJson.stringify(root), StandardCharsets.UTF_8);
        log.accept("Updated launcher profile in " + profilesFile.getFileName());
    }

    @SuppressWarnings("unchecked")
    private static String findMojangVersionJsonUrl(String mcVersion) throws Exception {
        Map<String, Object> manifest = MiniJson.parseObject(new String(fetchBytes(MOJANG_MANIFEST_URL), StandardCharsets.UTF_8));
        List<Object> versions = (List<Object>) manifest.get("versions");
        if (versions != null) {
            for (Object item : versions) {
                Map<String, Object> v = (Map<String, Object>) item;
                if (mcVersion.equals(v.get("id"))) {
                    return (String) v.get("url");
                }
            }
        }
        throw new IOException("Minecraft version '" + mcVersion + "' not found in Mojang manifest.");
    }

    @SuppressWarnings("unchecked")
    private static void downloadVanillaServerJar(String mcVersion, Path target, Consumer<String> log) throws Exception {
        String downloadUrl = null;
        String expectedSha1 = null;

        try {
            String versionJsonUrl = findMojangVersionJsonUrl(mcVersion);
            Map<String, Object> versionJson = MiniJson.parseObject(new String(fetchBytes(versionJsonUrl), StandardCharsets.UTF_8));
            Map<String, Object> downloads = (Map<String, Object>) versionJson.get("downloads");
            if (downloads != null && downloads.get("server") instanceof Map<?, ?> serverObj) {
                Map<String, Object> srv = (Map<String, Object>) serverObj;
                downloadUrl = (String) srv.get("url");
                expectedSha1 = (String) srv.get("sha1");
            }
        } catch (Exception ignored) {
        }

        if (downloadUrl == null) {
            downloadUrl = FALLBACK_MC_MAVEN + "/net/minecraft/server/" + mcVersion + "/server-" + mcVersion + ".jar";
        }

        downloadWithVerification(downloadUrl, target, expectedSha1, log);
    }

    private static void downloadArtifact(String mavenBaseUrl, ArtifactInfo art, Path libsDir, Consumer<String> log) throws Exception {
        Path target = libsDir.resolve(art.path());
        downloadWithVerification(mavenBaseUrl + "/" + art.path(), target, art.sha1(), log);
    }

    private static void downloadWithVerification(String url, Path target, String expectedSha1, Consumer<String> log) throws Exception {
        if (Files.isRegularFile(target) && expectedSha1 != null && !expectedSha1.isBlank()) {
            if (sha1File(target).equalsIgnoreCase(expectedSha1)) {
                log.accept("Verified cached " + target.getFileName());
                return;
            }
        }

        log.accept("Downloading " + target.getFileName() + "...");
        Files.createDirectories(target.getParent());
        Path tmp = target.resolveSibling(target.getFileName().toString() + ".tmp");

        if (url.startsWith("file:")) {
            Files.copy(Path.of(URI.create(url)), tmp, StandardCopyOption.REPLACE_EXISTING);
        } else {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .header("User-Agent", "GlassInstaller/1.0")
                    .GET()
                    .build();
            HttpResponse<Path> res = HTTP.send(req, HttpResponse.BodyHandlers.ofFile(tmp));
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                Files.deleteIfExists(tmp);
                throw new IOException("HTTP " + res.statusCode() + " downloading " + url);
            }
        }

        if (expectedSha1 != null && !expectedSha1.isBlank()) {
            String actual = sha1File(tmp);
            if (!actual.equalsIgnoreCase(expectedSha1)) {
                Files.deleteIfExists(tmp);
                throw new IOException("SHA-1 mismatch on " + target.getFileName() + " (expected " + expectedSha1 + ", got " + actual + ")");
            }
        }

        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
    }

    @SuppressWarnings("unchecked")
    public static List<VersionEntry> fetchVersions(String versionsUrl) throws Exception {
        byte[] raw = fetchBytes(versionsUrl);
        Map<String, Object> root = MiniJson.parseObject(new String(raw, StandardCharsets.UTF_8));
        String latest = String.valueOf(root.getOrDefault("latest", ""));
        List<Object> list = (List<Object>) root.get("versions");
        List<VersionEntry> out = new ArrayList<>();
        if (list == null) return out;

        for (Object obj : list) {
            Map<String, Object> v = (Map<String, Object>) obj;
            String glassVer = (String) v.get("glassVersion");
            String mcVer = (String) v.get("mcVersion");
            String mainClass = (String) v.getOrDefault("mainClass", "nl.orbinuity.glass.wrapper.Main");
            String serverMainClass = (String) v.getOrDefault("serverMainClass", "nl.orbinuity.glass.wrapper.ServerMain");
            Map<String, Object> arts = (Map<String, Object>) v.get("artifacts");

            out.add(new VersionEntry(
                    glassVer,
                    mcVer,
                    mainClass,
                    serverMainClass,
                    readArt((Map<String, Object>) arts.get("loader")),
                    readArt((Map<String, Object>) arts.get("wrapper")),
                    readArt((Map<String, Object>) arts.get("clientPatches")),
                    readArt((Map<String, Object>) arts.get("serverPatches")),
                    glassVer.equals(latest)
            ));
        }
        return out;
    }

    private static ArtifactInfo readArt(Map<String, Object> map) {
        return new ArtifactInfo(
                (String) map.get("maven"),
                (String) map.get("path"),
                (String) map.get("sha1"),
                ((Number) map.get("size")).longValue()
        );
    }

    private static byte[] fetchBytes(String url) throws Exception {
        if (url.startsWith("file:")) {
            return Files.readAllBytes(Path.of(URI.create(url)));
        }
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .header("User-Agent", "GlassInstaller/1.0")
                .GET()
                .build();
        HttpResponse<byte[]> res = HTTP.send(req, HttpResponse.BodyHandlers.ofByteArray());
        if (res.statusCode() < 200 || res.statusCode() >= 300) {
            throw new IOException("HTTP " + res.statusCode() + " fetching " + url);
        }
        return res.body();
    }

    private static String normalizeBaseUrl(String raw) {
        String trimmed = raw.trim();
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://") && !trimmed.startsWith("file:")) {
            trimmed = Path.of(trimmed).toAbsolutePath().normalize().toUri().toString();
        }
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static String normalizeTargetUrl(String raw) {
        String trimmed = raw.trim();
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://") && !trimmed.startsWith("file:")) {
            trimmed = Path.of(trimmed).toAbsolutePath().normalize().toUri().toString();
        }
        return trimmed;
    }

    public static Path getDefaultMinecraftDir() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String home = System.getProperty("user.home", ".");
        if (os.contains("win")) {
            String appData = System.getenv("APPDATA");
            return Path.of(appData != null ? appData : home, ".minecraft");
        } else if (os.contains("mac")) {
            return Path.of(home, "Library", "Application Support", "minecraft");
        }
        return Path.of(home, ".minecraft");
    }

    private static String sha1File(Path file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) {
                md.update(buf, 0, n);
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }
}