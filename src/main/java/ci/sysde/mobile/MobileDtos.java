package ci.sysde.mobile;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import ci.sysde.planning.PlanningDtos.AnnualPlan;
import ci.sysde.planning.PlanningDtos.PlanActivity;
import ci.sysde.realisation.RealisationDtos.Criterion;
import ci.sysde.referentiel.ReferentielDtos.Group;
import ci.sysde.referentiel.ReferentielDtos.Lot;
import ci.sysde.referentiel.ReferentielDtos.Section;
import ci.sysde.referentiel.ReferentielDtos.Sector;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** Charges utiles de l'API mobile (endpoints-back.md §3ter). */
public final class MobileDtos {

    private MobileDtos() {
    }

    /** Qui est connecté, tel que le serveur le voit aujourd'hui (jamais lu dans le jeton). */
    public record Me(UUID accountId, String matricule, String profile, UUID operatorId) {
    }

    /** Où en est une réalisation côté serveur : de quoi décider quoi renvoyer, et avec quelle version attendue. */
    public record RealisationState(UUID id, UUID lineId, String status, long version) {
    }

    /**
     * Paquet de départ du mobile. {@code plan} est nul pour un profil sans planning. Les participants ne sont pas
     * inclus (liste longue) : le mobile les pagine par {@code GET /participants}.
     */
    public record Bundle(OffsetDateTime generatedAt, int year, Me account, AnnualPlan plan, List<PlanActivity> activities,
                         List<Criterion> criteria, List<Sector> sectors, List<Lot> lots, List<Section> sections,
                         List<Group> groups, List<RealisationState> realisations, long unreadNotifications, List<Logo> logos,
                         List<VisitSheet> visitSheets) {
    }

    /**
     * Ce que la tablette préremplit dans le rapport de visite, pour chaque plantation des visites planifiées du compte. Ni le
     * contact ni le numéro de pièce du planteur. {@code programme} : les visites de cette plantation <b>au planning du compte</b>
     * (5 au plus).
     */
    public record VisitSheet(String plantationRef, String name, String code, String planterName, String planterNumber, String village,
                             String sectorCode, String sectorName, int lot, String section, BigDecimal hectares, Integer plantedYear,
                             Integer tappingYear, String cloneName, List<PlannedVisit> programme) {
    }

    public record PlannedVisit(UUID lineId, LocalDate plannedOn, LocalDate doneOn) {
    }

    /**
     * Un logo à garder sur l'appareil pour l'en-tête des rapports : celui de l'opérateur du compte et ceux des organismes.
     * Fichier : {@code GET /operateurs/{operatorId}/logo}, à reprendre seulement si {@code version} change.
     */
    public record Logo(UUID operatorId, String acronym, String type, String version) {
    }

    /** Signal de l'appareil à chaque synchronisation : qui il est, ce qui lui reste à envoyer. */
    public record SyncReport(@NotNull UUID deviceId, @Size(max = 100) String model, @Size(max = 50) String system,
                             @Size(max = 30) String appVersion, @NotNull @Min(0) Integer pending) {
    }
}
