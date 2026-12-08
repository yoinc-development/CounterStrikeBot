package ch.yoinc.tasks;

import ch.yoinc.http.CarthageException;
import ch.yoinc.http.ExternalApiConnection;
import ch.yoinc.model.internal.InternalUser;
import ch.yoinc.model.leetify.LeetifyMatchResponse;
import ch.yoinc.model.leetify.LeetifyPlayerStatsResponse;
import ch.yoinc.services.DataService;
import ch.yoinc.services.DiscordService;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.*;
import java.io.IOException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.List;

public class LeetifyTask implements ScheduledTask {

    private static final Logger log = LoggerFactory.getLogger(LeetifyTask.class);

    private DataService dataService;
    private DiscordService discordService;
    private ExternalApiConnection connection;

    @Override
    public void execute(JDA jda, Properties properties) {
        if (dataService == null) {
            dataService = new DataService(properties);
        }
        if (discordService == null) {
            discordService = new DiscordService();
        }
        if (connection == null) {
            connection = new ExternalApiConnection(properties);
        }
        dataService.setBotID(jda.getSelfUser().getId());

        try {
            List<InternalUser> internalUsers = dataService.getAllSteamUsers();

            //this map contains all newly played matches found during the next run of the
            //leetify task. its identifier is the match ID and the list contains all
            //match responses with this id. why? because that way it's easier to see if
            //for example a group has played in the same match. this would allow a different message
            //to be sent to the discord instead of the generic "person x has played a match."
            HashMap<String, List<LeetifyMatchResponse>> newlyPlayedMatches = setNewlyPlayedMatches(internalUsers);

            for (String matchID : newlyPlayedMatches.keySet()) {
                List<LeetifyMatchResponse> matches = newlyPlayedMatches.get(matchID);
                LeetifyMatchResponse match = matches.getFirst();
                MatchMode mode = modeFor(match.data_source);
                if (mode == null) {
                    log.debug("Skipping match {} with unsupported data source {}", matchID, match.data_source);
                    continue;
                }

                LeetifyPlayerStatsResponse firstStats = match.stats.getFirst();
                boolean hasWon = firstStats.rounds_won >= firstStats.rounds_lost; //tie is a victory, change my mind
                String result = hasWon ? "**won**." : "**lost**.";
                String footer = "Finished at " + formatFinishedAt(match.finished_at);

                EmbedBuilder matchEmbed;
                if (matches.size() > 1) {
                    List<LeetifyPlayerStatsResponse> statsList = new ArrayList<>();
                    for (LeetifyMatchResponse playerMatch : matches) {
                        statsList.add(playerMatch.stats.getFirst());
                    }
                    String players = String.join(", ", statsList.stream().map(s -> s.name).toList());

                    String description = players + " played a " + mode.label() + " match together and " + result
                            + "\n```\n" + buildPlayerTable(statsList) + "```";
                    matchEmbed = returnFilledEmbed(mode.title(), mode.color(), description, match.map_name, matchID, footer);
                } else {
                    matchEmbed = returnFilledEmbed(mode.title(), mode.color(),
                            firstStats.name + " played a " + mode.label() + " match and " + result,
                            match.map_name, matchID, footer);
                    matchEmbed
                            .addField("Kills", String.valueOf(firstStats.total_kills), true)
                            .addField("Deaths", String.valueOf(firstStats.total_deaths), true)
                            .addField("ADR", String.valueOf(firstStats.dpr), true)
                            .addField("Rating", discordService.formatRating(firstStats.leetify_rating), true)
                            .addField("CT Rating", discordService.formatRating(firstStats.ct_leetify_rating), true)
                            .addField("T Rating", discordService.formatRating(firstStats.t_leetify_rating), true);
                }
                sendMatchEmbed(jda, properties, matchEmbed.build());
            }
        } catch (InterruptedException | IOException | CarthageException ex) {
            log.error(ex.getMessage(), ex);
        }
    }

    void sendMatchEmbed(JDA jda, Properties properties, MessageEmbed embed) {
        String threadID = properties.getProperty("discord.leetifyThreadID");
        ThreadChannel thread = null;
        if (threadID != null && !threadID.isBlank() && !threadID.trim().equals("0")) {
            thread = jda.getThreadChannelById(threadID.trim());
            if (thread == null) {
                log.warn("Leetify thread {} not found, falling back to the home channel", threadID);
            }
        }

        if (thread == null) {
            Objects.requireNonNull(jda.getTextChannelById(properties.getProperty("discord.channelID")))
                    .sendMessageEmbeds(embed).queue();
            return;
        }

        ThreadChannel target = thread;
        if (target.isArchived()) {
            target.getManager().setArchived(false).queue(
                    unused -> target.sendMessageEmbeds(embed).queue(),
                    error -> log.error("Could not unarchive Leetify thread {}: {}", target.getId(), error.getMessage()));
        } else {
            target.sendMessageEmbeds(embed).queue();
        }
    }

    record MatchMode(String title, Color color, String label) {
    }

    static MatchMode modeFor(String dataSource) {
        if (dataSource == null) {
            return null;
        }
        return switch (dataSource) {
            case "faceit" -> new MatchMode("New Faceit Match", Color.ORANGE, "Faceit");
            case "matchmaking_wingman" -> new MatchMode("New Wingman Match", Color.GREEN, "Wingman");
            case "matchmaking", "matchmaking_competitive" -> new MatchMode("New Competitive Match", Color.YELLOW, "Competitive");
            default -> null;
        };
    }

    private static final DateTimeFormatter FINISHED_AT_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC);

    static String formatFinishedAt(Instant finishedAt) {
        return finishedAt == null ? "n/a" : FINISHED_AT_FORMAT.format(finishedAt);
    }

    private static final int TABLE_NAME_WIDTH = 10;

    String buildPlayerTable(List<LeetifyPlayerStatsResponse> stats) {
        List<LeetifyPlayerStatsResponse> sorted = new ArrayList<>(stats);
        sorted.sort(Comparator.comparing((LeetifyPlayerStatsResponse s) -> s.leetify_rating,
                Comparator.nullsLast(Comparator.reverseOrder())));

        StringBuilder table = new StringBuilder();
        table.append(String.format("%-" + TABLE_NAME_WIDTH + "s %-7s %-6s %s%n", "Player", "K/D", "ADR", "Rating"));
        for (LeetifyPlayerStatsResponse s : sorted) {
            String kd = (s.total_kills == null ? "-" : s.total_kills) + "/" + (s.total_deaths == null ? "-" : s.total_deaths);
            String adr = s.dpr == null ? "n/a" : String.format(Locale.US, "%.1f", s.dpr);
            table.append(String.format("%-" + TABLE_NAME_WIDTH + "s %-7s %-6s %s%n",
                    tableName(s.name), kd, adr, discordService.formatSignedRating(s.leetify_rating)));
        }
        return table.toString();
    }

    private static String tableName(String name) {
        String clean = (name == null ? "?" : name).replace('`', '\'').replaceAll("[\\r\\n]+", " ");
        if (clean.length() > TABLE_NAME_WIDTH) {
            return clean.substring(0, TABLE_NAME_WIDTH - 1) + "…";
        }
        return clean;
    }

    private EmbedBuilder returnFilledEmbed(String title, Color color, String description, String map_name, String matchID, String footer) {
        String DEFAULT_LEETIFY_URL = "https://leetify.com/app/match-details/%s/overview";
        String DEFAULT_MAP_LOGO_URL = "https://raw.githubusercontent.com/MurkyYT/cs2-map-icons/main/images/%s.png";
        String DEFAULT_MAP_URL = "https://raw.githubusercontent.com/MurkyYT/cs2-map-icons/main/images/thumbs/%s_1_png.png";

        EmbedBuilder returnEmbed = discordService.createEmbedBuilder(title, description, DEFAULT_MAP_URL.replace("%s", map_name), footer);
        returnEmbed
                .setTitle(title, DEFAULT_LEETIFY_URL.replace("%s", matchID))
                .setColor(color)
                .setThumbnail(DEFAULT_MAP_LOGO_URL.replace("%s", map_name));

        return returnEmbed;
    }

    private HashMap<String, List<LeetifyMatchResponse>> setNewlyPlayedMatches(List<InternalUser> steamInternalUsers) {
        HashMap<String, List<LeetifyMatchResponse>> results = new HashMap<>();

        try {
            for (InternalUser user : steamInternalUsers) {
                List<LeetifyMatchResponse> matches = connection.getPlayerMatchHistory(user.steamID, null);

                if (matches != null && !matches.isEmpty()) {
                    List<String> newMatches = dataService.insertAndGetNewMatches(matches, user.userID);

                    for (String matchID : newMatches) {
                        for (LeetifyMatchResponse match : matches) {
                            if (match.id.equals(matchID)) {
                                results.computeIfAbsent(matchID, k -> new ArrayList<>()).add(match);
                            }
                        }
                    }
                }

                try {
                    Thread.sleep(10000);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return results;
                }
            }
        } catch (InterruptedException | IOException | CarthageException ex) {
            log.error(ex.getMessage(), ex);
        }
        return results;
    }

    @Override
    public String getTaskName() {
        return "LeetifyTask";
    }
}
