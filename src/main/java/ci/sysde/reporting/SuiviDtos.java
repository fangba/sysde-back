package ci.sysde.reporting;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** Formats du suivi des réalisations (champs en anglais, camelCase). Les champs {@code null} sont absents du JSON. */
public final class SuiviDtos {

    private SuiviDtos() {
    }

    public record Technician(UUID accountId, String matricule, String profile, String lastName, String firstName) {
    }

    /**
     * Une activité à constater. {@code state} : A_VENIR (période non close, rien reçu), EN_RETARD (date de fin passée, rien reçu),
     * EN_COURS ou REALISEE. {@code anomaly} : SANS_GEO, HORS_SECTEUR, DOUBLON ou COURTE (voir le reporting). Une activité spontanée
     * ({@code spontaneous}) n'a ni ligne ni date prévue. {@code realisationId} ouvre le détail et les photos.
     * <p>{@code reportStatus} (visite de plantation réalisée seulement) : AUCUN, PDF_ATTENDU (données reçues) ou DISPONIBLE ;
     * {@code reportWithoutVisa} : un rapport est là, sans visa du contrôleur.
     */
    public record TrackedActivity(UUID lineId, UUID realisationId, boolean spontaneous, UUID activityId, String activity, String category,
                                  LocalDate plannedOn, LocalDate plannedEnd, Integer lotNumber, String sectionName, String groupName,
                                  String plantationName, String state, LocalDate doneOn, String anomaly, boolean hasPosition,
                                  int photoCount, int presentCount, String reportStatus, Boolean reportWithoutVisa) {
    }

    public record AccountTracking(Technician account, int year, List<TrackedActivity> activities) {
    }

    /**
     * Compteurs d'un technicien sur l'année : {@code planned} prévues, {@code done} prévues et réalisées, {@code late} en retard,
     * {@code toCheck} réalisées avec une anomalie (spontanées comprises), {@code spontaneous} activités spontanées (hors prévues).
     * {@code self} : la ligne de l'appelant (chef secteur).
     */
    public record TechnicianTracking(UUID accountId, String matricule, String profile, String lastName, String firstName, boolean self,
                                     int planned, int done, int late, int toCheck, int spontaneous) {
    }
}
