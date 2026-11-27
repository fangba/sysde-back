package ci.sysde.plantation;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import ci.sysde.common.BusinessException;
import ci.sysde.plantation.PlantationDtos.MapLotOption;
import ci.sysde.plantation.PlantationDtos.MapOperatorOption;
import ci.sysde.plantation.PlantationDtos.MapPlantation;
import ci.sysde.plantation.PlantationDtos.MapSectorOption;
import ci.sysde.plantation.Territoire.LotInfo;
import ci.sysde.security.Acteur;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Carte : catalogue des filtres et plantations avec leur contour. Le territoire visible suit le profil : AD et SU tout ;
 * CD son opérateur ; CS, SE et techniciens leur opérateur dans leurs secteurs (le serveur refuse tout autre secteur).
 */
@Service
class CarteService {

    private final Territoire territoire;
    private final PlantationService plantations;
    private final PlantationRepository depot;

    CarteService(Territoire territoire, PlantationService plantations, PlantationRepository depot) {
        this.territoire = territoire;
        this.plantations = plantations;
        this.depot = depot;
    }

    @Transactional(readOnly = true)
    List<MapOperatorOption> catalogue(Acteur acteur) {
        Map<UUID, List<String>> sections = territoire.sectionsParLot();
        Map<UUID, MapOperatorOption> operateurs = new LinkedHashMap<>();
        Map<UUID, Map<UUID, MapSectorOption>> secteurs = new LinkedHashMap<>();
        for (LotInfo l : territoire.visibles(acteur)) {
            if (l.operateurId() == null) {
                continue;                           // lot attribué à personne : rien à montrer sur la carte
            }
            var op = operateurs.computeIfAbsent(l.operateurId(),
                    id -> new MapOperatorOption(id, l.operateur(), l.operateurNom(), new ArrayList<>()));
            var parSecteur = secteurs.computeIfAbsent(l.operateurId(), id -> new LinkedHashMap<>());
            var secteur = parSecteur.computeIfAbsent(l.secteurId(), id -> {
                var s = new MapSectorOption(id, l.secteurCode(), l.secteurNom(), new ArrayList<>());
                op.sectors().add(s);
                return s;
            });
            secteur.lots().add(new MapLotOption(l.numero(), sections.getOrDefault(l.id(), List.of())));
        }
        return List.copyOf(operateurs.values());
    }

    /** Plantations géoréférencées d'un opérateur, avec leur contour ; les détruites ne sont montrées que si {@code detruites}. */
    @Transactional(readOnly = true)
    List<MapPlantation> plantations(Acteur acteur, UUID operateurId, UUID secteurId, Integer lot, String section, boolean detruites) {
        List<LotInfo> visibles = territoire.visibles(acteur);
        if (visibles.stream().noneMatch(l -> operateurId.equals(l.operateurId()))) {
            throw refuse("Cet opérateur n'est pas dans votre périmètre.");
        }
        if (secteurId != null && visibles.stream().noneMatch(l -> secteurId.equals(l.secteurId()))) {
            throw refuse("Ce secteur n'est pas dans votre périmètre.");
        }
        Map<UUID, LotInfo> lots = plantations.lotsVisibles(acteur, secteurId, operateurId, lot).stream()
                .collect(Collectors.toMap(LotInfo::id, l -> l, (a, b) -> a));
        return depot.carte(lots.keySet(), !detruites).stream()
                .filter(c -> !c.polygone().isEmpty())
                .map(c -> {
                    PlantationLue p = c.p();
                    LotInfo l = lots.get(p.lotId());
                    return new MapPlantation(p.id().toString(), p.code() != null ? p.code() : p.nom(),
                            p.planteurNom() == null ? "" : p.planteurNom(), l.operateurId(), l.secteurId(), l.numero(),
                            p.sectionNom() == null ? "" : p.sectionNom(),
                            p.superficieHa() == null ? BigDecimal.ZERO : p.superficieHa(), c.polygone());
                })
                .filter(m -> section == null || section.isBlank() || section.equals(m.section()))
                .toList();
    }

    private static BusinessException refuse(String message) {
        return new BusinessException(HttpStatus.FORBIDDEN, "ACCES_REFUSE", message);
    }
}
