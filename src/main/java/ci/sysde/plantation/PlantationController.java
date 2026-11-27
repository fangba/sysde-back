package ci.sysde.plantation;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

import ci.sysde.common.BusinessException;
import ci.sysde.plantation.PlantationDtos.ImportReport;
import ci.sysde.plantation.PlantationDtos.MapOperatorOption;
import ci.sysde.plantation.PlantationDtos.MapPlantation;
import ci.sysde.plantation.PlantationDtos.Plantation;
import ci.sysde.plantation.PlantationDtos.PlantationDetail;
import ci.sysde.plantation.PlantationDtos.PlantationInput;
import ci.sysde.plantation.PlantationDtos.SectionInput;
import ci.sysde.security.Acteur;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Plantations (endpoints-back.md §6) et carte (§7). Lecture : {@code VISUALISER_CARTE} ; affectation à une section :
 * {@code GERER_SECTION} et profil chef secteur.
 */
@RestController
@Validated
class PlantationController {

    private final PlantationService plantations;
    private final CarteService carte;
    private final PlantationsEcriture ecriture;
    private final ImportPlantations importPlantations;

    PlantationController(PlantationService plantations, CarteService carte, PlantationsEcriture ecriture,
                         ImportPlantations importPlantations) {
        this.plantations = plantations;
        this.carte = carte;
        this.ecriture = ecriture;
        this.importPlantations = importPlantations;
    }

    @GetMapping("/plantations")
    @PreAuthorize("hasAuthority('PERM_VISUALISER_CARTE')")
    List<Plantation> lister(@RequestParam(required = false) @Size(max = 100) String q, @RequestParam(required = false) Integer lot,
                            @RequestParam(required = false) UUID sectorId, @RequestParam(required = false) @Size(max = 10) String stage,
                            Authentication auth) {
        return plantations.lister(Acteur.depuis(auth), q, lot, sectorId, stage);
    }

    /** Le détail ; contact et pièce du planteur seulement pour qui gère les plantations de ce lot. */
    @GetMapping("/plantations/{id}")
    @PreAuthorize("hasAuthority('PERM_VISUALISER_CARTE')")
    PlantationDetail detail(@PathVariable String id, Authentication auth) {
        return ecriture.detail(Acteur.depuis(auth), id);
    }

    @PostMapping("/plantations")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('PERM_GERER_PLANTATION')")
    PlantationDetail creer(@Valid @RequestBody PlantationInput in, Authentication auth) {
        return ecriture.creer(Acteur.depuis(auth), entree(in));
    }

    @PutMapping("/plantations/{id}")
    @PreAuthorize("hasAuthority('PERM_GERER_PLANTATION')")
    PlantationDetail modifier(@PathVariable String id, @Valid @RequestBody PlantationInput in, Authentication auth) {
        return ecriture.modifier(Acteur.depuis(auth), id, entree(in), in.expectedVersion());
    }

    @DeleteMapping("/plantations/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAuthority('PERM_GERER_PLANTATION')")
    void supprimer(@PathVariable String id, Authentication auth) {
        ecriture.supprimer(Acteur.depuis(auth), id);
    }

    /** Import GeoJSON ou CSV. {@code simulation} (par défaut) : rien n'est enregistré, le rapport est celui d'un vrai import. */
    @PostMapping(value = "/plantations/import", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasAuthority('PERM_GERER_PLANTATION')")
    ImportReport importer(@RequestParam("file") MultipartFile fichier, @RequestParam(defaultValue = "true") boolean simulation,
                          Authentication auth) throws IOException {
        if (fichier.isEmpty()) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "REQUETE_INVALIDE", "Le fichier est vide.");
        }
        return importPlantations.importer(Acteur.depuis(auth), fichier.getOriginalFilename(), fichier.getBytes(), simulation);
    }

    @PutMapping("/plantations/{id}/section")
    @PreAuthorize("hasAuthority('PERM_GERER_SECTION')")
    Plantation affecter(@PathVariable String id, @RequestBody SectionInput in, Authentication auth) {
        return plantations.affecter(Acteur.depuis(auth), id, in.sectionId());
    }

    @GetMapping("/carte/catalogue")
    @PreAuthorize("hasAuthority('PERM_VISUALISER_CARTE')")
    List<MapOperatorOption> catalogue(Authentication auth) {
        return carte.catalogue(Acteur.depuis(auth));
    }

    @GetMapping("/carte/plantations")
    @PreAuthorize("hasAuthority('PERM_VISUALISER_CARTE')")
    List<MapPlantation> cartePlantations(@RequestParam UUID operatorId, @RequestParam(required = false) UUID sectorId,
                                         @RequestParam(required = false) Integer lot, @RequestParam(required = false) String section,
                                         @RequestParam(defaultValue = "false") boolean destroyed, Authentication auth) {
        return carte.plantations(Acteur.depuis(auth), operatorId, sectorId, lot, section, destroyed);
    }

    private static PlantationsEcriture.Entree entree(PlantationInput in) {
        String geoJson = in.geometry() == null || in.geometry().isNull() ? null : in.geometry().toString();
        return new PlantationsEcriture.Entree(in.name(), in.nationalNumber(), in.code(), in.lotId(), in.planterNationalNumber(),
                in.planterCode(), in.planterName(), in.planterContact(), in.idCardNumber(), in.idCardType(), in.geoCode(), geoJson,
                null, in.declaredHectares(), in.village(), in.cloneName(), in.plantedYear(), in.tappingYear(), in.destroyedYear());
    }
}
