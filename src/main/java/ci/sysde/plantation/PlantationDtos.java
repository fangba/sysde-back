package ci.sysde.plantation;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import tools.jackson.databind.JsonNode;

/** Charges utiles des plantations et de la carte (endpoints-back.md §6 et §7). */
public final class PlantationDtos {

    private PlantationDtos() {
    }

    /**
     * Une plantation, enrichie du territoire SysDE ({@code operator} = titulaire actuel du lot) et de sa section
     * ({@code sectionId} et {@code sectionName} nuls si elle n'est pas affectée ; {@code section} reprend le nom, ou vaut
     * « » : champ conservé pour le web actuel). {@code code} : le code de l'opérateur, à défaut le nom ;
     * {@code stage} : JEUNE, SAIGNEE ou DETRUITE. Le contact et le numéro de pièce du planteur n'y sont jamais.
     */
    public record Plantation(String id, String code, String name, String nationalNumber, String planterName,
                             String planterNationalNumber, String planterCode, String village, UUID operatorId,
                             String operator, UUID sectorId, String sectorCode, String sectorName, int lot, String section,
                             UUID sectionId, String sectionName, BigDecimal hectares, Integer plantedYear, Integer tappingYear,
                             Integer destroyedYear, @JsonProperty("clone") String cloneName, String stage, boolean geolocated,
                             String geoCode) {
    }

    /** Affectation d'une plantation à une section de son lot ; {@code sectionId} nul retire l'affectation. */
    public record SectionInput(UUID sectionId) {
    }


    /**
     * Création ou modification d'une plantation ({@code POST /plantations}, {@code PUT /plantations/{id}}). L'opérateur est
     * celui qui détient le lot, la section est l'affaire du chef secteur ({@code PUT /plantations/{id}/section}).
     * À la modification, tous les champs remplacent les anciens, sauf {@code geometry} (absent : le contour est gardé) et
     * {@code idCardNumber} (absent : le numéro de pièce est gardé ; vide : il est effacé).
     * {@code geometry} : GeoJSON Polygon ou MultiPolygon en WGS 84 ; {@code expectedVersion} : version lue, pour détecter une modification concurrente.
     */
    public record PlantationInput(
            @NotBlank @Size(max = 200) String name,
            @Size(max = 50) String nationalNumber,
            @Size(max = 50) String code,
            @NotNull UUID lotId,
            @Size(max = 50) String planterNationalNumber,
            @Size(max = 50) String planterCode,
            @Size(max = 200) String planterName,
            @Size(max = 50) String planterContact,
            @Size(max = 50) String idCardNumber,
            @Size(max = 30) String idCardType,
            @Size(max = 50) String geoCode,
            JsonNode geometry,
            BigDecimal declaredHectares,
            @Size(max = 150) String village,
            @Size(max = 50) @JsonProperty("clone") String cloneName,
            Integer plantedYear,
            Integer tappingYear,
            Integer destroyedYear,
            Long expectedVersion) {
    }

    /**
     * Une plantation avec ce qui n'apparaît jamais en liste : contact du planteur, type de pièce et numéro de pièce masqué
     * ({@code ••••1234}). Ces trois champs ne sont donnés qu'à qui peut gérer les plantations de ce lot.
     */
    public record PlantationDetail(@JsonUnwrapped Plantation plantation, BigDecimal declaredHectares, long version,
                                   String planterContact, String idCardType, String idCardNumberMasked) {
    }

    /** Une ligne refusée d'un import : numéro de ligne du fichier (en-tête = ligne 1 pour un CSV) et motif. */
    public record ImportRejection(int line, String reason) {
    }

    /**
     * Rapport d'un import. {@code simulation} : rien n'a été enregistré ; les chiffres sont ceux d'un vrai import.
     * {@code warnings} : à lire, ne bloque rien.
     */
    public record ImportReport(boolean simulation, int total, int created, int updated, int rejected,
                               List<ImportRejection> rejections, List<String> warnings) {
    }

    public record MapLotOption(int lot, List<String> sections) {
    }

    public record MapSectorOption(UUID id, String code, String name, List<MapLotOption> lots) {
    }

    public record MapOperatorOption(UUID id, String acronym, String name, List<MapSectorOption> sectors) {
    }

    /** {@code polygon} : sommets {@code [latitude, longitude]} dans l'ordre. */
    public record MapPlantation(String id, String name, String owner, UUID operatorId, UUID sectorId, int lot, String section,
                                BigDecimal hectares, List<double[]> polygon) {
    }
}
