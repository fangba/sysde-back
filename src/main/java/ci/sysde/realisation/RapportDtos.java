package ci.sysde.realisation;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

/**
 * Rapport de visite de plantation (formulaire FIRCA / APROMAC). Les champs reprennent le formulaire : tout ce qui n'a pas été
 * saisi est absent (case vide du PDF). Les longueurs sont bornées : le formulaire tient sur une page.
 */
public final class RapportDtos {

    private RapportDtos() {
    }

    public record Position(@NotNull @DecimalMin("-90") @DecimalMax("90") BigDecimal latitude,
                           @NotNull @DecimalMin("-180") @DecimalMax("180") BigDecimal longitude,
                           BigDecimal altitudeM) {
    }

    /** L'en-tête tel qu'il est imprimé : une copie, la fiche de la plantation peut changer ensuite. */
    public record Header(@NotNull LocalDate visitDate, LocalTime startTime, LocalTime endTime,
                         @Size(max = 80) String sector, @Size(max = 40) String lot, @Size(max = 80) String section,
                         @Size(max = 80) String village, @Size(max = 120) String planterName, @Size(max = 50) String planterNumber,
                         @Size(max = 80) String planterContact, Boolean resident, @Valid Position position) {
    }

    /** Une ligne des données physiques (3 au plus). */
    public record Parcel(@Min(1900) @Max(2100) Integer plantedYear, @PositiveOrZero BigDecimal hectares,
                         @Size(max = 30) String spacing, @PositiveOrZero Integer density, @Size(max = 30) String cloneName,
                         @Min(1900) @Max(2100) Integer tappingYear, @PositiveOrZero Integer liveTrees,
                         @PositiveOrZero Integer openedTrees, @PositiveOrZero Integer totalTappedTrees,
                         @Size(max = 20) String frequency) {
    }

    public record ProgrammedVisit(LocalDate plannedOn, LocalDate doneOn) {
    }

    public record Recommendation(@Size(max = 160) String finding, @Size(max = 160) String cause, @Size(max = 160) String action,
                                 @Size(max = 60) String owner) {
    }

    public record Reporter(@NotBlank @Size(max = 120) String name, @Size(max = 80) String role, @Size(max = 80) String contact,
                           @NotNull Boolean signed) {
    }

    /** Planteur ou son représentant. {@code present} : le planteur lui-même était là. */
    public record Planter(@NotNull Boolean present, @Size(max = 120) String representativeName,
                          @Size(max = 80) String representativeRole, @Size(max = 80) String representativeContact,
                          @NotNull Boolean signed, LocalDate signedOn) {
    }

    /** Visa du contrôleur, facultatif. */
    public record Controller(@Size(max = 120) String name, @NotNull Boolean signed) {
    }

    /** {@code findings} : constats du formulaire, code du critère vers BON, MOYEN ou MAUVAIS (les codes sont ceux du modèle). */
    public record VisitReport(
            @NotNull @Valid Header header,
            @Size(max = 3) List<@Valid @NotNull Parcel> parcels,
            @Size(max = 5) List<@Valid @NotNull ProgrammedVisit> programme,
            @PositiveOrZero @Max(999) Integer tappersNeeded,
            @Size(max = 80) Map<@Pattern(regexp = "[A-Z0-9_]{2,60}") String, @NotNull @Pattern(regexp = "BON|MOYEN|MAUVAIS") String> findings,
            LocalDate tappingStartDate,
            @Size(max = 40) String passageLine,
            @Size(max = 40) String passageTree,
            @Size(max = 9) List<@Valid @NotNull Recommendation> recommendations,
            @NotNull @Valid Reporter reporter,
            @NotNull @Valid Planter planter,
            Boolean tapperPresent,
            @NotNull @Valid Controller controller,
            LocalDate nextVisitOn,
            @Size(max = 120) String receptionPlace) {
    }

    /** {@code number} : créé par la tablette. {@code establishedAt} : clôture sur l'appareil. */
    public record ReportInput(
            @NotBlank @Pattern(regexp = "[A-Z0-9-]{5,60}") String number,
            @NotNull @Pattern(regexp = "VISITE_PLANTATION") String model,
            @NotNull @Min(1) Integer modelVersion,
            @NotNull OffsetDateTime establishedAt,
            @NotNull @Valid VisitReport content) {
    }

    /** {@code hasPdf} faux : les données sont arrivées, le fichier pas encore. */
    public record Report(UUID realisationId, int version, String number, String model, int modelVersion, OffsetDateTime establishedAt,
                         OffsetDateTime receivedAt, boolean hasPdf, Integer pdfSize, OffsetDateTime pdfReceivedAt,
                         boolean controllerSigned, VisitReport content) {
    }
}
