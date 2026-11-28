package ci.sysde.referentiel;

import java.io.IOException;
import java.util.UUID;

import ci.sysde.common.BusinessException;
import ci.sysde.referentiel.ReferentielDtos.Operator;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Logo d'un opérateur ou d'un organisme. Écriture : {@code GERER_REFERENTIEL}. Lecture : tout compte connecté, car un rapport porte
 * le logo de l'opérateur <b>et</b> ceux des organismes (FIRCA, APROMAC) ; un logo est une marque publique.
 */
@RestController
class LogoController {

    private final LogoService logos;

    LogoController(LogoService logos) {
        this.logos = logos;
    }

    @PutMapping(value = "/operateurs/{id}/logo", consumes = {MediaType.IMAGE_JPEG_VALUE, MediaType.IMAGE_PNG_VALUE})
    @PreAuthorize("hasAuthority('PERM_GERER_REFERENTIEL')")
    Operator envoyer(@PathVariable UUID id, HttpServletRequest requete) throws IOException {
        long max = logos.tailleMax();
        if (requete.getContentLengthLong() > max) {
            throw trop(max);
        }
        byte[] contenu = requete.getInputStream().readNBytes((int) max + 1);
        if (contenu.length > max) {
            throw trop(max);
        }
        return logos.enregistrer(id, contenu);
    }

    @GetMapping("/operateurs/{id}/logo")
    ResponseEntity<byte[]> lire(@PathVariable UUID id) {
        var f = logos.contenu(id);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(f.type()))
                .cacheControl(CacheControl.noCache().cachePrivate())
                .header("X-Content-Type-Options", "nosniff").body(f.octets());
    }

    @DeleteMapping("/operateurs/{id}/logo")
    @PreAuthorize("hasAuthority('PERM_GERER_REFERENTIEL')")
    Operator retirer(@PathVariable UUID id) {
        return logos.retirer(id);
    }

    private static BusinessException trop(long max) {
        return new BusinessException(HttpStatus.CONTENT_TOO_LARGE, "LOGO_TROP_VOLUMINEUX",
                "Le logo dépasse " + (max / 1024) + " Kio.");
    }
}
