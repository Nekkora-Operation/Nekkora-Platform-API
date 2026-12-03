-- Nekkora Platform - Permissoes do catalogo e das demandas (CATALOGO-SALDO-001, entrega E1).
-- Contrato: docs/catalogo-saldo-001/CONTRATO.md.
--
-- CANDIDATA ate a aprovacao do PR. Vem depois da 080.
--
-- O QUE FAZ: duas permissoes NOVAS, de escopo de AMBIENTE DE TRABALHO (papeis de ambiente so recebem permissoes de ambiente):
--   - catalog.read: consultar o catalogo comercial (so leitura; nenhum preco por organizacao). ORG_ADMIN, WORKSPACE_ADMIN, OPERATOR
--     e VIEWER.
--   - demand.request: solicitar e cancelar demandas gratuitas NO AMBIENTE (D10 = b). ORG_ADMIN (todos os ambientes, como as demais
--     permissoes de ambiente) e WORKSPACE_ADMIN (so os ambientes em que tem o papel). OPERATOR e VIEWER NAO recebem.
--
-- NENHUMA PERMISSAO FINANCEIRA: contract.sign, quote.approve e finance.read sao da E2 (nao autorizada). org.manage NAO e reutilizado.
--
-- REVERSAO (manual, enquanto nenhuma atribuicao depender delas):
--   BEGIN;
--   DELETE FROM public.role_permissions WHERE permission_id IN (SELECT permission_id FROM public.permissions WHERE code IN ('catalog.read', 'demand.request'));
--   DELETE FROM public.permissions WHERE code IN ('catalog.read', 'demand.request');
--   COMMIT;
--
-- SEM ELEVACAO: so linhas de catalogo, como a 009 e a 071.

BEGIN;

DO $$
BEGIN
    IF to_regclass('public.demands') IS NULL THEN
        RAISE EXCEPTION '081: a 080 nao foi aplicada';
    END IF;
    IF EXISTS (SELECT 1 FROM public.permissions WHERE code IN ('catalog.read', 'demand.request')) THEN
        RAISE EXCEPTION '081: as permissoes ja existem';
    END IF;
END;
$$;

INSERT INTO public.permissions (code, description) VALUES
    ('catalog.read', 'Consultar o catalogo comercial da Nekkora (so leitura)'),
    ('demand.request', 'Solicitar e cancelar demandas gratuitas no ambiente de trabalho (nao gera cobranca, credito nem licenca)');
INSERT INTO public.role_permissions (role_id, permission_id)
SELECT r.role_id, p.permission_id FROM public.roles r, public.permissions p
 WHERE (p.code = 'catalog.read' AND r.code IN ('ORG_ADMIN', 'WORKSPACE_ADMIN', 'OPERATOR', 'VIEWER'))
    OR (p.code = 'demand.request' AND r.code IN ('ORG_ADMIN', 'WORKSPACE_ADMIN'));

DO $$
BEGIN
    IF (SELECT count(*) FROM public.role_permissions rp JOIN public.permissions p ON p.permission_id = rp.permission_id
         WHERE p.code = 'catalog.read') <> 4
       OR (SELECT count(*) FROM public.role_permissions rp JOIN public.permissions p ON p.permission_id = rp.permission_id
            WHERE p.code = 'demand.request') <> 2 THEN
        RAISE EXCEPTION '081: atribuicao fora do previsto';
    END IF;
END;
$$;

COMMIT;
