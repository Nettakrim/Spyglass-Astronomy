package com.nettakrim.spyglass_astronomy;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.Base64.Decoder;
import java.util.Base64.Encoder;
import java.util.stream.Stream;

import com.nettakrim.spyglass_astronomy.mixin.ClientLevelAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.world.level.storage.LevelResource;

public class SpaceDataManager {
    public static final int SAVE_FORMAT = 1;

    private long starSeed;
    private long planetSeed;
    private float yearLength;
    private int starCount; // old style encoding would break at 4096, but theres actually space for 32768 stars!

    private final long seedHash;
    private final File data;
    private final Path storagePath;
    private final boolean isWorldFolder;

    private ArrayList<StarData> starDatas;
    private ArrayList<OrbitingBodyData> orbitingBodyDatas;

    private int changesMade;

    public SpaceDataManager(ClientLevel world) {
        Optional<Path> localPath = getLocalStorage();
        this.isWorldFolder = localPath.isPresent();
        storagePath = localPath.orElse(getGlobalStorage(world));

        seedHash = longHash(getCurrentWorldOrServerName(world));

        String fileName = storagePath + "/data.txt";
        data = new File(fileName);

        tryMigrateOldData();
        loadDataFromFile();
    }

    static public Path getGlobalStorage(ClientLevel world){
        return SpyglassAstronomyClient.client.gameDirectory.toPath()
            .resolve(".spyglass_astronomy")
            .resolve(getCurrentWorldOrServerName(world).replaceAll("[\\\\/:*?\"<>|]", "_"))
            ;
    }

    static public Optional<Path> getLocalStorage(){
        IntegratedServer localServer = Minecraft.getInstance().getSingleplayerServer();
        if (localServer == null)
            return Optional.empty();

        return Optional.of(
            localServer.getWorldPath(LevelResource.ROOT)
                .resolve("data")
                .resolve("spyglass_astronomy")
        );
    }

    private void tryMigrateOldData() {
        if (data.exists()) return;

        // 1.0.12 -> 1.0.13 moved data to world folders (1.21)
        // 1.0.28 -> 1.1.0 moved from separate seeds to a single data.txt (26.4)

        // i think the move to world folders also fixed some edge cases where i think local servers would get put in unknown/
        // but the removal of biome seeds means this cant be recovered as reliably, it should be fine for most players though

        try {
            if (!tryMigrateBest(storagePath, false)) {
                // migrate from old location
                tryMigrateBest(getGlobalStorage(null), true);
            }
        } catch (IOException e) {
            SpyglassAstronomyClient.LOGGER.error("Failed to migrate old data:", e);
        }
    }

    private boolean tryMigrateBest(Path directory, boolean isOld) throws IOException {
        if (!directory.toFile().exists()) {
            return false;
        }

        Path best = null;

        try (Stream<Path> stream = Files.list(directory)) {
            List<Path> files = stream.toList();
            int count = files.size();
            if (count == 1) {
                best = files.getFirst();
            } else if (count > 1) {
                // find the file with the most progress, by checking line count
                SpyglassAstronomyClient.LOGGER.info("Multiple candidates to migrate, finding longest...");
                int bestLength = 0;
                for (Path path : files) {
                    int currentLength = 0;
                    Scanner scanner = new Scanner(path);
                    while (scanner.hasNextLine()) {
                        scanner.nextLine();
                        currentLength++;
                    }
                    if (currentLength > bestLength) {
                        bestLength = currentLength;
                        best = path;
                    }
                }
            }
        }

        if (best == null) {
            return false;
        }

        try {
            Files.createDirectories(storagePath);
            Files.copy(best, data.toPath());
            SpyglassAstronomyClient.LOGGER.info(isWorldFolder ? (isOld ? "Migrated old astronomy data into the world's folder." : "Migrated best progress into new file") : "Migrated old astronomy data to the correct server folder.");
        }
        catch (IOException e){
            SpyglassAstronomyClient.LOGGER.error("Failed to migrate old data:", e);
        }

        return true;
    }

    public void loadDataFromFile() {
        if (!data.exists()) {
            loadDataFromLineIterator(null);
            return;
        }

        try {
            Scanner scanner = new Scanner(data);

            loadDataFromLineIterator(new Iterator<>() {
                @Override
                public boolean hasNext() {
                    return scanner.hasNextLine();
                }

                @Override
                public String next() {
                    return scanner.nextLine();
                }
            });

            scanner.close();
            changesMade = 0;
        } catch (IOException e) {
            SpyglassAstronomyClient.LOGGER.info("Failed to load data");
        }
    }

    public void saveDataToFile() {
        if (changesMade == 0) return;
        try {
            if (!data.exists()) {
                Files.createDirectories(storagePath);
            }
            FileWriter writer = new FileWriter(data);

            writer.write(dataToString());
            writer.close();
            changesMade = 0;
        } catch (IOException e) {
            SpyglassAstronomyClient.LOGGER.info("Failed to save data");
        }
    }

    public void loadDataFromLineIterator(Iterator<String> lineIterator) {
        // default settings, for new worlds, or when loading fails
        starSeed = seedHash;
        planetSeed = seedHash;
        yearLength = 8f;
        starCount = 1024;
        starDatas = new ArrayList<>();
        orbitingBodyDatas = new ArrayList<>();

        if (lineIterator == null) {
            return;
        }

        int stage = 0;
        int starIndex = 0;
        Decoder decoder = Base64.getDecoder();

        while (lineIterator.hasNext()) {
            String s = lineIterator.next();
            if (s.equals("---")) {
                stage++;
                continue;
            }
            try {
                switch (stage) {
                    case 0 -> {
                        //int format = Integer.parseInt(s.replace("Spyglass Astronomy - Format: ", ""));
                        // format == 0 will be missing some data, but defaulting accounts for this
                    }
                    case 1 -> {
                        String[] seeds = s.split(" ");
                        if (seeds.length == 1) {
                            starSeed = Long.parseLong(s);
                            planetSeed = starSeed;
                        } else {
                            starSeed = Long.parseLong(seeds[0]);
                            planetSeed = Long.parseLong(seeds[1]);
                        }
                    }
                    case 2 -> {
                        String[] constellationParts = s.split(" \\| ");
                        SpyglassAstronomyClient.constellations.add(decodeConstellation(decoder, constellationParts[0], constellationParts[1]));
                    }
                    case 3 -> {
                        int starSplit = s.indexOf(' ');
                        starIndex += Integer.parseInt(s.substring(0, starSplit));
                        String starName = s.substring(starSplit + 1);
                        starDatas.add(new StarData(starIndex, starName));
                    }
                    case 4 -> {
                        int orbitingBodySplit = s.indexOf(' ');
                        int orbitingBodyIndex = Integer.parseInt(s.substring(0, orbitingBodySplit));
                        String orbitingBodyName = s.substring(orbitingBodySplit + 1);
                        orbitingBodyDatas.add(new OrbitingBodyData(orbitingBodyIndex, orbitingBodyName));
                    }
                    case 5 -> {
                        String[] parts = s.split(" ");
                        setStarCount(Integer.parseInt(parts[0]));
                        if (parts.length > 1) {
                            setYearLength(Float.parseFloat(parts[1]));
                        }
                    }
                }
            } catch (Exception e) {
                SpyglassAstronomyClient.LOGGER.info("Failed to load line in stage "+stage);
            }
        }
    }

    public String dataToString() {
        StringBuilder s = new StringBuilder("Spyglass Astronomy - Format: "+SAVE_FORMAT);
        s.append("\n---\n");
        s.append(starSeed);
        if (planetSeed != starSeed) {
            s.append(' ');
            s.append(planetSeed);
        }
        s.append("\n---");
        Encoder encoder = Base64.getEncoder();
        for (Constellation constellation : SpyglassAstronomyClient.constellations) {
            s.append('\n');
            s.append(encodeConstellation(encoder, constellation));
        }
        s.append("\n---");
        int lastIndex = 0;
        for (Star star : SpyglassAstronomyClient.stars) {
            if (!star.isUnnamed()) {
                s.append('\n');
                s.append(star.index - lastIndex).append(" ").append(star.name);
                lastIndex = star.index;
            }
        }
        s.append("\n---");
        int index = 0;
        for (OrbitingBody orbitingBody : SpyglassAstronomyClient.orbitingBodies) {
            if (!orbitingBody.isUnnamed()) {
                s.append('\n');
                s.append(index).append(" ").append(orbitingBody.name);
            }
            index++;
        }
        s.append("\n---\n");
        s.append(starCount);
        s.append(" ");
        s.append(yearLength);
        s.append("\n---");

        return s.toString();
    }

    public static String encodeConstellation(Encoder encoder, Constellation constellation) {
        if (encoder == null) {
            encoder = Base64.getEncoder();
        }
        StringBuilder encodedConstellation = new StringBuilder(constellation.name + " | ");
        for (StarLine line : constellation.getLines()) {
            encodedConstellation.append(encodeStarLine(encoder, line.getStars()));
        }
        return encodedConstellation.toString();
    }

    private static String encodeStarLine(Encoder encoder, Star[] stars) {
        int starA = stars[0].index;
        int starB = stars[1].index;

        // 0-4095
        long combined = ((starA & 4095L) << 8L) | ((starB & 4095L) << 20L);
        // 4096-32768
        int extra = (starA >> 12) | ((starB >> 12) << 3);

        ByteBuffer bb = ByteBuffer.allocate(Long.BYTES);
        bb.putLong(combined | ((extra & 15L) << 4L) | ((extra & 48L) << 28L));
        byte[] array = bb.array();
        return encoder.encodeToString(array).substring(5,10);
    }

    public static Constellation decodeConstellation(Decoder decoder, String name, String lines) {
        if (decoder == null) {
            decoder = Base64.getDecoder();
        }
        Constellation constellation = new Constellation();
        constellation.name = name;
        int continueIf = lines.length()-5;
        for (int x = 0; x <= continueIf; x+=5) {
            constellation.addLine(decodeStarLine(decoder, lines.substring(x, x+5)));
        }
        return constellation;
    }

    private static StarLine decodeStarLine(Decoder decoder, String s) {
        byte[] array = decoder.decode("AAAAA"+s+"A");
        ByteBuffer bb = ByteBuffer.allocate(Long.BYTES);
        bb.put(array);
        bb.rewind();
        long combined = bb.getLong();

        // 0-4095
        int starA = (int)((combined >> 8) & 4095);
        int starB = (int)((combined >> 20) & 4095);

        // 4096-32768
        int extra = (int)(((combined >> 28L) & 48L) | ((combined >> 4L) & 15L));
        starA += (extra & 7) << 12;
        starB += (extra & 56) << 9;

        return new StarLine(starA, starB, false);
    }

    public long getStarSeed() {
        return starSeed;
    }

    public void setStarSeed(long starSeed) {
        this.starSeed = starSeed;
    }

    public long getPlanetSeed() {
        return planetSeed;
    }

    public void setPlanetSeed(long planetSeed) {
        this.planetSeed = planetSeed;
    }

    public float getYearLength() {
        return yearLength;
    }

    public void setYearLength(float yearLength) {
        this.yearLength = yearLength;
    }

    public void setStarCount(int starCount) {
        this.starCount = Math.clamp(starCount,0,32768);
    }

    public int getStarCount() {
        return starCount;
    }

    private static String getCurrentWorldOrServerName(ClientLevel world) {
        // https://github.com/Johni0702/bobby/blob/master/src/main/java/de/johni0702/minecraft/bobby/FakeChunkManager.java#L357
        IntegratedServer integratedServer = SpyglassAstronomyClient.client.getSingleplayerServer();
        if (integratedServer != null) {
            return integratedServer.getWorldData().getLevelName();
        }

        if (world != null) {
            ClientPacketListener clientPlayNetworkHandler = ((ClientLevelAccessor)world).getConnection();
            if (clientPlayNetworkHandler != null) {
                ServerData serverInfo = clientPlayNetworkHandler.getServerData();
                if (serverInfo != null) {
                    if (serverInfo.isRealm()) {
                        return "realm";
                    }
                    return serverInfo.ip.replace(':', '_');
                }
            }
        }

        return "unknown";
    }

    public void backupStars() {
        // regenerating space clears star names, for them to be returned, starDatas needs to be populated
        starDatas = new ArrayList<>();
        for (Star star : SpyglassAstronomyClient.stars) {
            if (!star.isUnnamed()) {
                starDatas.add(new StarData(star.index, star.name));
            }
        }
    }

    public void loadStarDatas() {
        if (starDatas == null) return;
        for (StarData starData : starDatas) {
            if (starData.index < SpyglassAstronomyClient.stars.size()) {
                SpyglassAstronomyClient.stars.get(starData.index).name = starData.name;
            }
        }
        starDatas = null;
    }

    public void backupOrbitingBodies() {
        orbitingBodyDatas = new ArrayList<>();
        int i = 0;
        for (OrbitingBody orbitingBody : SpyglassAstronomyClient.orbitingBodies) {
            if (!orbitingBody.isUnnamed()) {
                orbitingBodyDatas.add(new OrbitingBodyData(i, orbitingBody.name));
            }
            i++;
        }
    }

    public void loadOrbitingBodyDatas() {
        if (orbitingBodyDatas == null) return;
        for (OrbitingBodyData orbitingBodyData : orbitingBodyDatas) {
            SpyglassAstronomyClient.orbitingBodies.get(orbitingBodyData.index).name = orbitingBodyData.name;
        }
        orbitingBodyDatas = null;
    }

    public static void makeChange() {
        SpyglassAstronomyClient.spaceDataManager.changesMade++;
        SpyglassAstronomyClient.updateKnowledge();
    }

    public static int getChanges() {
        return SpyglassAstronomyClient.spaceDataManager.changesMade;
    }

    public record StarData (int index, String name) {}

    public record OrbitingBodyData (int index, String name) {}

    // 26.4 made biome seeds no longer accessible on client, so it needs to be gotten from the world/server name instead
    private static long longHash(String s) {
        // String.hashCode returns an int, this is a similar algorithm, but it returns a long
        long hash = 0;
        for (int i = 0; i < s.length(); i++) {
            hash*=0x5DEECE66DL;
            hash+=s.charAt(i);
        }
        return hash;
    }

    public long getDefaultSeed() {
        // originally used https://github.com/Johni0702/bobby/blob/d2024a2d63c63d0bccf2eafcab17dd7bf9d26710/src/main/java/de/johni0702/minecraft/bobby/FakeChunkManager.java#L86
        return seedHash;
    }
}
