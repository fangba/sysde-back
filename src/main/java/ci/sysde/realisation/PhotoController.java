package ci.sysde.realisation;

import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import ci.sysde.common.BusinessException;
import ci.sysde.realisation.RealisationDtos.Photo;
import ci.sysde.security.Acteur;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Photos des réalisations (endpoints-back.md §3bis). Envoi : {@code REALISER_ACTIVITE} ; lecture : {@code CONSULTER_ACTIVITE}. */
@RestController
class PhotoController {

    private final PhotoService photos;

    PhotoController(PhotoService photos) {
        this.photos = photos;
    }

    /**
     * Envoi (ou renvoi) d'une photo : le corps est le fichier lui-même (JPEG ou PNG), l'identifiant celui de l'appareil. Toujours
     * 200 : le rejeu est sans effet. La taille est contrôlée <b>avant</b> de tout lire : un fichier trop gros est refusé (413).
     */
    @PutMapping(value = "/realisations/{id}/photos/{photoId}", consumes = {MediaType.IMAGE_JPEG_VALUE, MediaType.IMAGE_PNG_VALUE})
    @PreAuthorize("hasAuthority('PERM_REALISER_ACTIVITE')")
    Photo envoyer(@PathVariable UUID id, @PathVariable UUID photoId, @RequestParam(required = false) OffsetDateTime takenAt,
                  HttpServletRequest requete, Authentication auth) throws IOException {
        long max = photos.tailleMax();
        if (requete.getContentLengthLong() > max) {
            throw trop(max);
        }
        byte[] contenu = requete.getInputStream().readNBytes((int) max + 1);
        if (contenu.length > max) {
            throw trop(max);
        }
        return photos.recevoir(Acteur.depuis(auth), id, photoId, contenu, takenAt);
    }

    @GetMapping("/realisations/{id}/photos")
    @PreAuthorize("hasAuthority('PERM_CONSULTER_ACTIVITE')")
    List<Photo> lister(@PathVariable UUID id, Authentication auth) {
        return photos.lister(Acteur.depuis(auth), id);
    }

    /** Le fichier lui-même, avec son type. Même visibilité que la réalisation. */
    @GetMapping("/realisations/{id}/photos/{photoId}")
    @PreAuthorize("hasAuthority('PERM_CONSULTER_ACTIVITE')")
    ResponseEntity<byte[]> telecharger(@PathVariable UUID id, @PathVariable UUID photoId, Authentication auth) {
        var f = photos.contenu(Acteur.depuis(auth), id, photoId);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(f.type()))
                .cacheControl(CacheControl.noCache().cachePrivate())
                .header("X-Content-Type-Options", "nosniff").body(f.octets());
    }

    private static BusinessException trop(long max) {
        return new BusinessException(HttpStatus.CONTENT_TOO_LARGE, "PHOTO_TROP_VOLUMINEUSE",
                "La photo dépasse " + (max / (1024 * 1024)) + " Mio.");
    }
}
